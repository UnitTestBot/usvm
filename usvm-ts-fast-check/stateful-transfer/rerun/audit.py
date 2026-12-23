"""Cross-check the local selector study against native campaign receipts, without running USVM."""
import argparse
from collections import Counter, defaultdict
import csv
from hashlib import sha256
import json
from pathlib import Path
from statistics import mean, median


def read(path):
    return json.loads(path.read_bytes())


def write(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf8")


def table(path):
    with path.open(newline="") as stream:
        return list(csv.DictReader(stream))


def export(path, rows):
    with path.open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def step_receipts(base, out):
    batches = ("run", "hint/hint", "components/components", "ranges/ranges")
    changes = Counter()
    exceptional, hints = [], {}
    statements = Counter()
    for batch in batches:
        name = batch + ".jsonl"
        now = list(map(json.loads, (out / "step-results" / name).read_bytes().splitlines()))
        old = list(map(json.loads, (base / "selectors" / name).read_bytes().splitlines()))
        assert len(old) == len(now)
        for row, previous in zip(now, old):
            assert row["stepLimit"] == 3500
            for field in ("term", "seed", "arm", "steps", "stepLimit"):
                assert row[field] == previous[field], (batch, field)
            for field in ("step", "outcome", "args"):
                changed = [v[field] for v in row["events"]] != [v[field] for v in previous["events"]]
                changes[field] += changed
            changes["runs"] += 1
            changes["events"] += len(row["events"])
            if row["status"] not in ("VIOLATION_REACHED", "NO_VIOLATION_REACHED"):
                exceptional.append(dict(batch=batch, old=previous["status"], **{
                    k: row[k] for k in ("arm", "term", "seed", "status")
                }))
            if row["arm"] == "HINT":
                panel = "interior" if batch.startswith("ranges") else "main"
                key = panel, row["term"], row["seed"]
                assert key not in hints
                hints[key] = row
                statements.update(row["replayStatus"])

    write(out / "replication-audit.json", dict(differences=changes, exceptions=exceptional,
                                               hintRuns=len(hints), hintReplays=statements))
    return hints


def step_effects(out):
    result = []
    for group, name in (("main", "outcomes"), ("interior", "interior-outcomes")):
        times = defaultdict(dict)
        for r in table(out / "step-results" / (name + ".csv")):
            if r["arm"] in ("HINT", "BFS", "MIX", "NEAR"):
                key = (r["term"], r["seed"], r["branch"])
                assert key not in times[r["arm"]]
                times[r["arm"]][key] = int(r["step"])

        for arm, mapping in times.items():
            assert mapping.keys() == times["HINT"].keys()
            pairs = defaultdict(list)
            for (name, seed, _), steps in mapping.items():
                pairs[name, seed].append(steps)
            by_program = defaultdict(list)
            for (name, _), values in pairs.items():
                by_program[name].append(mean(values))
            result.append(dict(panel=group, policy=arm, pairs=len(pairs), programs=len(by_program),
                               step200=sum(x <= 200 for x in mapping.values()), total=len(mapping),
                               mean_pair=mean(mean(v) for v in pairs.values()),
                               mean_program=mean(mean(v) for v in by_program.values())))
    export(out / "steps.csv", result)


def native_check(out, hints):
    observations = []
    def inspect(folder, suite, panel, term, seed):
        file = folder / "campaign.json"
        if not file.exists():
            return

        result = read(file)["result"]
        symbolic = result.get("symbolic") or {}
        guide = symbolic.get("edgeGuidance") or {}
        label = next((x for x in guide.get("diagnostics", []) if x.startswith("Coverage selector: ")), "")
        selections = guide.get("selections", [])
        omitted = guide.get("omittedSelections", 0)
        count = len(selections) + omitted
        steps = hints[panel, term, seed]
        expected = [x["outcome"] for x in steps["events"]]
        actual = [x["expectedOutcome"] for x in symbolic.get("completedInputs", [])]
        different = [x for x in selections if x.get("coverageTurnHeadId") is not None
                     and x["coverageTurnHeadId"] != x["stateId"]]
        observations.append(dict(suite=suite, panel=panel, term=term, seed=seed, selector=label,
                                 status=symbolic.get("status"), overlaySteps=steps["steps"],
                                 selections=count, omitted=omitted, visibleNonHead=len(different),
                                 sameCount=steps["steps"] == count, sameVerdicts=expected == actual,
                                 replayPriority=guide.get("prioritizeNativeReplay")))
    for job in read(out / "directions/native/plan.json")["jobs"]:
        if job["arm"] == "G":
            name, seed = job["name"], job["seed"]
            inspect(out / "directions/native" / name / str(seed) / "G", "directions", "main", name, seed)
    for suite in ("latency", "latency-original"):
        if not (out / suite / "finish.json").exists():
            continue
        for job in read(out / suite / "plan.json")["jobs"]:
            if job["policy"] == "HINT":
                name, seed = job["name"], job["seed"]
                inspect(out / suite / name / str(seed) / "HINT", suite, "main", name, seed)
    for suite in ("real", "real-extra"):
        for line in (out / suite / "jobs.jsonl").read_bytes().splitlines():
            job = json.loads(line)
            if job["arm"] in ("H", "G"):
                inspect(out / suite / job["label"], suite, job["panel"], job["term"], job["seed"])
    export(out / "selector-receipts.csv", observations)


def clocks(out):
    parent = out / "directions"
    rows = table(parent / "timing.csv")
    hard = {(r["name"], r["seed"], r["arm"]): r for r in rows if r["name"] != "control"}
    diffs = []
    for left, right in (("G", "S"), ("G", "PS"), ("PS", "S")):
        candidates = [(r, hard[k[0], k[1], right]) for k, r in hard.items() if k[2] == left]
        for metric in ("first", "t50", "t75", "t100", "false", "official", "wall"):
            for quiet in (False, True):
                comparable = [(a, b) for a, b in candidates if a[metric] and b[metric]]
                if quiet:
                    comparable = [(a, b) for a, b in comparable if a["busy"] == b["busy"] == "False"]
                delta = [float(a[metric])-float(b[metric]) for a, b in comparable]
                diffs.append(dict(left=left, right=right, quiet=quiet, metric=metric, count=len(delta),
                                  earlier=sum(v < 0 for v in delta), equal=delta.count(0),
                                  later=sum(v > 0 for v in delta), medianMs=median(delta) if delta else None))
    export(out / "paired-clocks.csv", diffs)

    evidence = []
    for log in read(parent / "native/finish.json")["logs"]:
        folder = parent / "native" / log["name"] / str(log["seed"]) / log["arm"]
        data = (folder / "campaign.json").read_bytes()
        assert sha256(data).hexdigest() == log["hash"]
        r = json.loads(data)["result"]
        confirmation = r.get("confirmation") or {}
        candidate = confirmation.get("candidate") or {}
        false = [t for t in r.get("symbolicInputReplays", []) + r.get("symbolicGoalReplays", [])
                 if not t["reusedConfirmation"] and t["completedWithinDeadline"]
                 and (t.get("replay") or {}).get("outcome") == "FALSE"]
        earliest = min(false, key=lambda t: t["nativeValidationFinishedAtMillis"], default=None)
        official = r.get("confirmationFinishedAtMillis")
        first = earliest["nativeValidationFinishedAtMillis"] if earliest else None
        same = earliest and earliest["candidate"]["inputs"] == candidate.get("inputs")
        evidence.append(dict(name=log["name"], seed=log["seed"], arm=log["arm"], firstReplayFalse=first,
                             confirmedAt=official, status=confirmation.get("status"), sameInputs=same,
                             delayMs=official-first if first is not None and official is not None else None))
    export(out / "confirmation.csv", evidence)


def phase_overlap(out):
    path = out / "real-extra-report/runs.json"
    if not path.exists():
        return

    overlap = defaultdict(Counter)
    for r in read(path):
        if r["arm"] == "P" or not r["verifiedInBudget"]:
            continue
        symbolic = set().union(*(e["branches"] for e in r["events"]))
        initial = set(r["branches"]) - set(r["added"])
        assert initial | symbolic == set(r["branches"])
        overlap[r["panel"], r["arm"]].update(pairs=1, pbtOnly=len(initial - symbolic),
                                              both=len(symbolic & initial), symbolicOnly=len(symbolic - initial),
                                              skippedDuplicates=r.get("skipped", 0), total=len(r["branches"]))
    if overlap:
        export(out / "phase-overlap.csv", [dict(panel=k[0], arm=k[1], **v) for k, v in sorted(overlap.items())])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("out", type=Path)
    args = parser.parse_args()

    assert __debug__
    hints = step_receipts(args.base, args.out)
    step_effects(args.out)
    native_check(args.out, hints)
    clocks(args.out)
    phase_overlap(args.out)
