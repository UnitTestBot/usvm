"""Independent fast-check integers vs HINT on the same 30 client/seed pairs as #714."""
import argparse
from collections import Counter, defaultdict
import csv
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "clients"))
from analyze import audit_case, checker
from paired import arm_summary
from run import execute, verify
from study import STUDY, check_request, opened, paired_schedule, save, sha


def load(path):
    return json.loads(path.read_bytes())


def plain_pairs(z, source, jobs):
    """Use frozen first-appearance order for pairs, alternating the arm that starts each pair."""
    by_label = {job["label"]: job for job in jobs}
    grouped = defaultdict(dict)
    for job, request in paired_schedule(z):
        if job["wave"] != "source":
            continue
        path = source / job["label"] / "request.json"
        original = load(path)
        check_request(source, job, request, original)
        assert by_label[job["label"]] == dict(job, sha256=sha(path.read_bytes()))
        assert original["property"].get("generator") is None
        request = dict(request, configuration=request["configuration"].copy())
        assert request["configuration"].pop("inputSampling") == "source-neighbors"
        assert original["configuration"].pop("inputSampling") == "source-neighbors"
        key = job["term"], job["seed"]
        grouped[key][job["arm"]] = (job, request, original)
    assert len(grouped) == 30
    for index, pair in enumerate(grouped.values()):
        assert set(pair) == {"P", "G"}
        order = "PG" if index % 2 == 0 else "GP"
        for arm in order:
            yield pair[arm]


def initialize(z, source, work, jobs):
    planned = list(plain_pairs(z, source, jobs))
    work.mkdir(parents=True)
    for folder in ("panel-local", "panel-upstream"):
        (work / folder).symlink_to(source / folder, target_is_directory=True)
    manifest = work / "jobs.jsonl"
    with manifest.open("x") as stream:
        for job, _, expected in planned:
            dest = work / job["label"] / "request.json"
            save(dest, expected)
            print(json.dumps(dict(job, sha256=sha(dest.read_bytes())), sort_keys=True), file=stream)
    save(work / "pins.json", dict(study=STUDY, sourceJobs=sha((source / "jobs.jsonl").read_bytes()),
                                   jobs=sha(manifest.read_bytes()), baseline="independent fast-check integers",
                                   removed="configuration.inputSampling", workers=1, order="PG, GP alternating"))


def checked(z, source, work, template):
    pins = load(work / "pins.json")
    assert pins["study"] == STUDY
    assert pins["sourceJobs"] == sha((source / "jobs.jsonl").read_bytes())
    data = (work / "jobs.jsonl").read_bytes()
    assert pins["jobs"] == sha(data)
    jobs = [json.loads(line) for line in data.splitlines()]
    original_pairs = list(plain_pairs(z, source, template))
    assert len(jobs) == len(original_pairs) == 60
    for job, (parent, request, expected) in zip(jobs, original_pairs):
        path = work / job["label"] / "request.json"
        assert job == dict(parent, sha256=sha(path.read_bytes()))
        assert load(path) == expected
        check_request(work, job, request, expected)
        yield job, request


def collect(items, source, work, engine, cp, node, hint, *, limit):
    java = Path(os.environ["JAVA_HOME"]) / "bin/java"
    assert java.is_file()
    assert subprocess.check_output([node, "--version"]).strip() == b"v22.23.1"
    with TemporaryDirectory(dir=work) as directory:
        adapters = Path(directory) / "adapters"
        adapter = adapters / "source"
        shutil.copytree(source / "adapters/source", adapter)
        (adapter / "node_modules").symlink_to(engine / "arithmetic/node_modules", target_is_directory=True)

        attempts = 0
        for index, (job, _) in enumerate(items, start=1):
            if (work / "STOP").exists() or (limit is not None and attempts >= limit):
                return
            folder = work / job["label"]
            process = folder / "process.json"
            if process.exists():
                saved = load(process)
                assert all(saved[k] == v for k, v in job.items())
                assert saved["hintSha256"] == hint and saved["workers"] == 1
                if "campaignSha256" in saved:
                    assert saved["campaignSha256"] == sha((folder / "campaign.json").read_bytes())
                continue

            print(f"{index}/{len(items)}", flush=True)
            execute(job, work, engine, adapters, java, node, cp, hint, workers=1)
            attempts += 1


def totals(cases, denominators):
    totals = dict(n=len(cases))
    for metric in ("target", "branches"):
        observed = {"P": set(), "G": set()}
        differences = []
        for (term, seed), pair in cases.items():
            sizes = {}
            for arm, row in pair.items():
                hits = [1] if row["hit"] else []
                sites = row["branches"] if metric == "branches" else hits
                if not row["checked"]:
                    sites = []
                observed[arm].update((term, seed, site) for site in sites)
                sizes[arm] = len(sites)
            differences.append(sizes["G"] - sizes["P"])
        p, g = observed["P"], observed["G"]
        terms = {term for term, _ in cases}
        denominator = sum(denominators[t] for t, _ in cases) if metric == "branches" else len(cases)
        pooled = sum(denominators[t] for t in terms) if metric == "branches" else len(terms)
        totals[metric] = dict(P=len(p), G=len(g), denominator=denominator,
                              added=len(g-p), lost=len(p-g), shared=len(g & p),
                              uniqueP=len({(t, site) for t, _, site in p}),
                              uniqueG=len({(t, site) for t, _, site in g}), uniqueDenominator=pooled,
                              wins=sum(d > 0 for d in differences), ties=differences.count(0),
                              losses=sum(d < 0 for d in differences))
    return totals


def summarize(rows, denominators, out):
    cases = defaultdict(dict)
    for r in rows:
        cases[r["term"], r["seed"]][r["arm"]] = r
    assert len(rows) == 60 and len(cases) == 30
    matched, active, strict, records = {}, {}, {}, []
    for key, pair in cases.items():
        p, g = pair["P"], pair["G"]
        valid = p["checked"] and g["checked"] and g.get("counts", {}).get("pbt") == 160
        same = bool(valid and p.get("prefix") and p["prefix"] == g.get("prefix"))
        if same:
            matched[key] = pair
            if g.get("hint"):
                active[key] = pair
            if p["strict"] and g["strict"]:
                strict[key] = pair
        record = dict(client=key[0], seed=key[1], matched=same, active=g.get("active"), strict=key in strict,
                      denominator=denominators[key[0]])
        for arm, row in pair.items():
            record[arm + "_checked"] = row["checked"]
            record[arm + "_status"] = row.get("status") or row.get("stop")
            record[arm + "_draws"] = row.get("counts", {}).get("pbt")
            record[arm + "_target"] = int(row["hit"]) if row["checked"] else None
            record[arm + "_branches"] = len(row["branches"]) if row["checked"] else None
            record[arm + "_error"] = row.get("error")
        records.append(record)
    report = dict(allAttempts=totals(cases, denominators), matched=totals(matched, denominators),
                  matchedActiveHint=totals(active, denominators), strict=totals(strict, denominators),
                  activeG=Counter(c["G"].get("active") or "unavailable" for c in cases.values()),
                  arms={a: arm_summary([c[a] for c in cases.values()]) for a in "PG"},
                  clients={t: totals({k: v for k, v in cases.items() if k[0] == t}, denominators)
                           for t in sorted(denominators)})
    with (out / "pairs.csv").open("x", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=records[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(records)
    return report


def analyze(z, work, engine, node, items, hint, out):
    out.mkdir(parents=True)
    rows, denominators = [], {}
    groups = defaultdict(list)
    for job, request in items:
        groups[job["term"]].append((job, request))
        assert (work / job["label"] / "process.json").is_file(), job["label"]

    with checker(z, out) as (checks, script):
        for term, group in groups.items():
            batch = audit_case(z, work, out, engine, node, checks, script, group, hint)
            receipt = load(out / "receipts/paired/source" / (term + ".json"))
            sites = {str(c["at"]) + "-" + b for c in receipt["conditions"] for b in "01"}
            assert len(sites) == 2 * len(receipt["conditions"])
            assert all(set(r["branches"]) <= sites for r in batch)
            denominators[term] = len(sites)
            rows.extend(batch)
    save(out / "runs.json", rows)
    summary = summarize(rows, denominators, out)
    summary.update(study=STUDY, hintSha256=hint, budgetMs=18000, prefixLimitMs=6000, workers=1,
                   generator="independent fast-check integers with no inputSampling",
                   denominator="Two outcomes per syntactic if in the client's designated source module.",
                   missing="No verified contribution on unscored attempts. Missing observations stay blank in pairs.csv.")
    save(out / "summary.json", summary)
    for section in ("allAttempts", "matched", "matchedActiveHint", "strict"):
        print(section, summary[section])
    if any(not r["checked"] for r in rows):
        raise SystemExit(2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("root", type=Path)
    parser.add_argument("--stage", choices=("plan", "check", "collect", "analyze", "all"), required=True)
    parser.add_argument("--limit", type=int)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    root = args.root.resolve()
    source, work = root / "matched-clients", root / "plain/ten"
    engine = args.base.resolve() / "selectors/engine"
    jobs, cp, node, hint = verify(source, engine)
    with opened(args.base / "directions/real/usvm-pbt-study.zip") as z:
        if args.stage in ("plan", "all"):
            initialize(z, source, work, jobs)
        items = list(checked(z, source, work, jobs))
        print("Verified", len(items), "requests, one worker, no inputSampling", hint, flush=True)
        if args.stage in ("collect", "all"):
            collect(items, source, work, engine, cp, node, hint, limit=args.limit)
        if args.stage in ("analyze", "all"):
            analyze(z, work, engine, node, items, hint, args.output or work / "report")


if __name__ == "__main__":
    main()
