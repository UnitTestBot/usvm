"""Compare the two selectors on every main #785 guided request. Keep both attempts."""
import argparse
import csv
import json
import os
from pathlib import Path
from statistics import median
import subprocess

from analyze import run_cell
from evidence import controls, tools
from frozen import archive, check_request, save, schedule, sha
from run import verify, execute
from timing_extra import stamp_run


def plan(z, work, jobs):
    ordered = [x for x in schedule(z) if x["panel"] == "main" and x["arm"] == "G"]
    assert len(ordered) == 24
    known = {j["label"]: j for j in jobs}
    for index, job in enumerate(ordered):
        ref = known[job["label"]]
        data = Path(ref["request"]).read_bytes()
        assert sha(data) == ref["sha256"]
        request = json.loads(data)
        check_request(z, job, request, work=work / "real")
        assert request["prioritizeNativeReplay"] and request["skipKnownPbtInputs"]
        assert request["statementCoverageFeedback"] and request["configuration"]["timeoutMillis"] == 18000
        policies = ("MIX", "HINT") if index % 2 == 0 else ("HINT", "MIX")
        for position, policy in enumerate(policies, start=1):
            folder = work / "policy" / policy / job["label"]
            yield dict(job, policy=policy, position=position, sha256=sha(data),
                       request=str(folder / "request.json"), campaign=str(folder / "campaign.json"))


def paired(rows):
    assert len(rows) == 48
    for i in range(0, len(rows), 2):
        a, b = rows[i:i+2]
        assert a["label"] == b["label"]
        group = {r["policy"]: r for r in [a, b]}
        hint, mix = group["HINT"], group["MIX"]
        scored = hint["verifiedInBudget"] and mix["verifiedInBudget"]
        same = scored and hint["branches"] == mix["branches"]
        record = dict(client=a["term"], seed=a["seed"], first=a["policy"], scored=scored,
                      same=same, strict=same and a["comparable"] and b["comparable"],
                      quiet=not any(r.get("flags") or r.get("loadUnavailable") for r in (a, b)))
        for name in ("HINT", "MIX"):
            r = group[name]
            record[name+"_count"] = len(r["branches"]) if r["verifiedInBudget"] else None
            record[name+"_wall"] = r.get("wallMs")
            record[name+"_status"] = r.get("status")
            record[name+"_active"] = r.get("active")
            record[name+"_last"] = r["last"]
        for key in ("HINT_only", "MIX_only", "delta_last", "delta_wall"):
            record[key] = None
        if scored:
            record["HINT_only"] = len(set(hint["branches"]) - set(mix["branches"]))
            record["MIX_only"] = len(set(mix["branches"]) - set(hint["branches"]))
            record["delta_wall"] = hint["wallMs"] - mix["wallMs"]
        if same and hint["last"] is not None and mix["last"] is not None:
            record["delta_last"] = hint["last"] - mix["last"]
        yield record


def analyze(z, args, jobs, hint):
    work = args.work
    out = work / "policy-report"
    out.mkdir()
    rows = []
    with tools(z, out, args.base / "selector-audit", "node") as (inputs, paths):
        refs = controls(z, work / "real-controls")
        for job in jobs:
            policy = job["policy"]
            ref = refs[job["panel"], job["term"], job["seed"]]
            row = run_cell(z, work / "policy" / policy, out / policy, job, ref, inputs, paths,
                           native=True, hint=hint, policy=policy, sources=work / "real")
            row["policy"] = policy
            stamps = stamp_run(row, ref)
            row["last"] = max((t for t, _ in stamps.values()), default=None)
            rows.append(row)
    save(out / "runs.json", rows)
    pairs = list(paired(rows))
    with (out / "pairs.csv").open("x", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=pairs[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(pairs)

    def difference(key, cohort):
        values = [p[key] for p in cohort if p[key] is not None]
        return dict(n=len(values), earlier=sum(x < 0 for x in values), later=sum(x > 0 for x in values),
                    equal=values.count(0), median_ms=median(values) if values else None)

    summary = dict(planned=len(pairs), scored=sum(p["scored"] for p in pairs),
                   same=sum(p["same"] for p in pairs), strict=sum(p["strict"] for p in pairs))
    for key in ("HINT_only", "MIX_only", "HINT_count", "MIX_count"):
        summary[key] = sum(p[key] for p in pairs if p["scored"])
    for key in ("same", "strict", "quiet", "scored"):
        cohort = [p for p in pairs if p[key]]
        summary["delta_"+key] = {k: difference(k, cohort) for k in ("delta_last", "delta_wall")}
    save(out / "summary.json", summary)
    print(summary)
    if summary["scored"] != len(pairs):
        raise SystemExit(2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--stage", choices=["plan", "collect", "analyze", "all"], default="all")
    args = parser.parse_args()
    args.work = args.work.resolve()
    engine = (args.base / "selectors/engine").resolve()
    known, cp, hint = verify(args.work / "real", engine)
    dest = args.work / "policy"
    with archive(args.base / "directions/real/usvm-real-classes-v2.zip") as z:
        jobs = list(plan(z, args.work, known))
        frozen = dict(sha=hint, jobs=jobs, driver=sha(Path(__file__).read_bytes()))
        if args.stage in ("plan", "all"):
            dest.mkdir()
            for job in jobs:
                path = Path(job["request"])
                path.parent.mkdir(parents=True)
                path.write_bytes((args.work / "real" / job["label"] / "request.json").read_bytes())
            save(dest / "plan.json", frozen)
        assert json.loads((dest / "plan.json").read_bytes()) == frozen
        for job in jobs:
            assert sha(Path(job["request"]).read_bytes()) == job["sha256"]

        if args.stage in ("all", "collect"):
            java = Path(os.environ["JAVA_HOME"]) / "bin/java"
            assert subprocess.check_output(["node", "--version"]).strip() == b"v22.23.1"
            for index, job in enumerate(jobs, start=1):
                if (dest / "STOP").exists():
                    return
                path = Path(job["campaign"]).parent / "process.json"
                if path.exists():
                    record = json.loads(path.read_bytes())
                    assert all(record[k] == v for k, v in job.items())
                    continue
                print(index, job["label"], job["policy"], flush=True)
                result = execute(job, engine, cp, java, hint, selector=job["policy"])
                print(result.get("selector"), result.get("status"), result["wallMs"], flush=True)

        if args.stage in ("all", "analyze"):
            analyze(z, args, jobs, hint)


if __name__ == "__main__":
    main()
