"""Audit the newly produced trials with the original validators and independent table checks."""
from collections import Counter
import csv
import json
import os
import sys

from sources import PROBES, SEEDS, digest, read, require


def table(file, rows):
    with file.open("w", newline="", encoding="utf-8") as stream:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]), delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def load_table(file, expected):
    with file.open(encoding="utf-8", newline="") as stream:
        rows = list(csv.DictReader(stream, delimiter="\t"))
    require(len(rows) == expected, f"Wrong number of records in {file}")
    return rows


def tests(out, section, run):
    base = out / "stateful-transfer"
    cases = sorted(base.rglob("*.test.cjs"))
    require(cases, "No tests included")
    if section == "continuation":
        os.environ["INTERVAL_HISTORY"] = "1"
    run("node", "--test", "--test-concurrency=1", "--test-reporter=spec", *cases, output=out / "tests.log")


def continuation(out, run):
    summary = {}
    for panel, root, seeds in [("main", out, SEEDS), ("next", out / "next-seed", (806031,))]:
        base, study = root / "stateful-transfer", root / "study"
        verify = root / "verified.json"
        compare = root / "validation/study-comparison.json"
        compare.parent.mkdir(exist_ok=True)
        run("node", out / "verify.cjs", base, study, panel, output=verify)
        run("node", root / "all-observations.cjs", "check", base, study, root / "sensitivity",
            output=root / "sensitivity-check.log")
        run(sys.executable, "-B", out / "tables.py", root, panel)
        run("node", out / "validation/compare.cjs", base, study, panel, output=compare)

        audited, compared = read(verify), read(compare)
        require(audited["seeds"] == compared["seeds"] == list(seeds), "Wrong seed panel")
        require(audited["identicalPrefixes"] and audited["scoresReproduced"], "Inconsistent replay")
        require(not compared["differences"] and not compared["errors"], "Generated-client replay disagrees")
        trials = load_table(root / "trials.tsv", 20 * len(seeds))
        keys = {(r["case"], r["seed"], r["method"]) for r in trials}
        require(len(keys) == len(trials), "Repeated trial")
        counts = Counter(r["status"] for r in trials)
        observations = [r for r in trials if r["method"] == "all-observations"]
        require(len(observations) == 3 * len(seeds), "Missing all-observations data")
        summary[panel] = dict(seeds=seeds, runs=len(trials), statuses=counts, original=audited,
                              allObservations=dict(runs=len(observations),
                                                   proposals=sum(int(r["proposals"]) for r in observations),
                                                   matches=sum(int(r["matches"]) for r in observations)),
                              replay=compared["totals"], losses=compared["losses"])
    return summary


def check_probes(out, run, laws):
    probes = []
    for variant in PROBES:
        run("node", laws / "editor-probe.cjs", "check", out / "probe", variant)
        folder = out / "probe" / variant
        request = read(folder / "request.json")
        require(request["configuration"]["seed"] == 806131 and request["completedInputLimit"] == 512,
                f"Incorrect probe settings for {variant}")
        result = read(folder / "analysis.json")
        rows = result["records"]
        probes.append(dict(variant=variant, status=result["status"], stop=result["stop"],
                           unresolved=result.get("unresolved"), omitted=result["omitted"], inputs=len(rows),
                           rejected=sum(not row["ok"] for row in rows),
                           disagreed=sum(not row["agrees"] for row in rows),
                           referenceFalse=sum(not row["recovered"] for row in rows)))
    table(out / "probes.tsv", probes)
    return probes


def discovery(out, run, laws):
    for script, report in (("discover", "discovery"), ("generalize", "generalization"), ("identities", "identities")):
        run("node", laws / (script + ".cjs"), output=out / (report + ".json"))
    narrow, wide = read(out / "discovery.json"), read(out / "generalization.json")
    require(narrow["sha256"] == wide["sha256"], "Different editor sources")
    guards = []
    for scope, result in (("replacements", narrow), ("general", wide)):
        fresh = result["validation"]
        for kind, score in (("prior", fresh.get("prior")), ("selected", fresh.get("checked", fresh))):
            if score is None:
                continue
            require(0 <= score["accepted"] <= fresh["tested"], "Invalid validation counts")
            guards.append(dict(scope=scope, kind=kind, guard=score["guard"], selection=result["discovery"]["tested"],
                               validation=fresh["tested"], accepted=score["accepted"],
                               falsePositives=score["falsePositives"], falseNegatives=score["falseNegatives"]))
    table(out / "guards.tsv", guards)

    identities = read(out / "identities.json")
    require(len(identities["laws"]) == identities["stats"]["distinctUpToRenaming"], "Missing identities")
    table(out / "identities.tsv", identities["laws"])
    replication = identities["replication"]
    modes = [identities["baseline"], *identities["followUp"]]
    detected = []
    for stage, records in (("original", modes), ("replication", replication["results"])):
        for record in records:
            for edit in record["edits"]:
                hits = edit["detected"]
                detected.append(dict(stage=stage, observation=record["observation"], subtraction=record["subtraction"],
                                     edit=edit["id"], identities=len(hits), differences=sum(h["differences"] for h in hits)))
    table(out / "identity-edits.tsv", detected)
    return dict(guards=guards, identitySearch=identities["stats"], replication=replication["check"])


def transfer(out, run, laws):
    run("node", laws / "transfer.cjs", out / "series", output=out / "transfer.json")
    data = read(out / "transfer.json")
    rows = []
    for r in data["rows"]:
        naive, nearby = r["naiveFailures"] or {}, r["neighbours"] or {}
        rows.append(dict(name=r["name"], seed=r["seed"], arm=r["arm"], tested=r["tested"],
                         afterPrefix=r["afterPrefix"], initialNaive=naive.get("initial"),
                         moreNaive=naive.get("additional"), prefixEdits=len(r["prefix"]),
                         addedEdits=len(r["additional"]), centres=nearby.get("centres"),
                         extra=nearby.get("extra"), neighbourEdits=" ".join(nearby.get("added", []))))
    require(len({(r["name"], r["seed"], r["arm"]) for r in rows}) == len(rows) == 30, "Missing transfer trials")
    table(out / "transfer.tsv", rows)
    table(out / "neighbours.tsv", data["equalCount"])
    return dict(scope=data["scope"], runs=len(rows), tested=sum(r["tested"] for r in rows))


def properties(out, run):
    laws, series = out / "stateful-transfer/laws", out / "series"
    run("node", laws / "score.cjs", series, output=out / "scores.json")
    run(sys.executable, "-B", out / "audit.py", series, output=out / "audit.json")
    run(sys.executable, "-B", out / "tables.py", out, out)
    trials = load_table(out / "trials.tsv", 60)
    totals = read(out / "audit.json")["totals"]
    require(len(trials) == totals["runs"], "Inconsistent trial count")
    return dict(series=totals, probes=check_probes(out, run, laws), discovery=discovery(out, run, laws),
                transfer=transfer(out, run, laws))


def comparison(out, run):
    code, study = out / "stateful-transfer/contrast", out / "study"
    run("node", code / "controls.cjs", study, output=out / "controls.json")
    run("node", code / "audit.cjs", study, output=out / "audit.json")
    run("node", code / "audit.cjs", study, "--inputs", output=out / "inputs-audit.json")
    run(sys.executable, "-B", out / "table.py", out / "inputs-audit.json", output=out / "table.tsv")
    basic, raw = read(out / "audit.json"), read(out / "inputs-audit.json")
    plan = read(study / "plan.json")
    require(len(plan["seeds"]) == 5 and plan["budget"] == 12000, "Unexpected comparison budget")
    trials = load_table(out / "table.tsv", 20)
    expected = [(name, seed) for seed in plan["seeds"] for name in plan["order"]]
    require([(row["name"], int(row["seed"])) for row in trials] == expected, "Incorrect order")
    for row in raw["rows"]:
        jazzer = row["jazzer"]
        if row["prefixHits"] == 0:
            inputs = jazzer.pop("inputs")
            require(inputs["calls"] == jazzer["calls"], "Partial concrete input audit")
    require(basic == raw, "Summary and raw replay audits differ")
    arms = {arm: Counter(row[arm] for row in trials) for arm in ("symbolic", "jazzer")}
    return dict(pairs=len(trials), budgetMillis=plan["budget"], seeds=plan["seeds"], arms=arms,
                concreteCalls=sum(int(r["calls"]) for r in trials),
                symbolicPredictions=sum(int(r["predictions"] or 0) for r in trials),
                disagreements=sum(int(r["disagreed"] or 0) for r in trials))


def audit(section, out, run):
    tests(out, section, run)
    reports = {"continuation": continuation, "properties": properties, "comparison": comparison}
    summary = reports[section](out, run)
    tables = {str(p.relative_to(out)): digest(p.read_bytes()) for p in sorted(out.rglob("*.tsv"))}
    result = dict(section=section, mode="SYMBOLIC_ONLY", feedback=False,
                  engine=read(out / "runtime.json")["engine"], tables=tables, summary=summary)
    (out / "summary.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2))
