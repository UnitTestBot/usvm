"""Paired sensitivity test of the per-query limit on every retained trial with SOLVER_UNKNOWN."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path

from audit import load_checks, trial, verify_plan
from compare import summarized, supported, side_by_side
from launch import frozen_engine, inspect, read, run, save, serialized, sha, verify_runtime

NEW_LIMIT = 1000
ROOT = "solver1000"


def candidates(base, trials):
    jobs = verify_plan(base)
    assert len(trials) == len(jobs)
    for t in trials:
        if not supported(t):
            continue
        statuses = {t[arm]["status"] for arm in "USG"}
        if "SOLVER_UNKNOWN" not in statuses:
            continue

        key = t["P"]["term"], t["P"]["seed"]
        original = jobs[key]
        result = {"P": original["P"]}
        for arm in sorted("USG", key=lambda a: original[a]["position"]):
            before = original[arm]
            inspect(base, before)
            path = base / before["label"]
            artifact = read(path / "campaign.json")
            assert artifact["result"]["symbolic"]["status"] == t[arm]["status"]
            request = read(path / "request.json")
            assert request["solverTimeoutMillis"] == 250 and request["configuration"]["timeoutMillis"] == 18_000
            data = serialized(dict(request, solverTimeoutMillis=NEW_LIMIT))
            job = dict(before, label=ROOT + "/" + before["label"], requestSha256=sha(data),
                       previous=before["requestSha256"], solverTimeoutMillis=NEW_LIMIT)
            result[arm] = job, data
        yield t, result


def planned(base, groups, *, init=False):
    folder = base / ROOT
    name = folder / "plan.json"
    plan = dict(original=sha((base / "trials.json").read_bytes()), solverTimeoutMillis=NEW_LIMIT,
                budget=18_000, lanes=2, jobs=[jobs[a][0] for _, jobs in groups for a in jobs if a != "P"])
    if init and not name.exists():
        folder.mkdir(exist_ok=True)
        save(name, plan)
    assert read(name) == plan
    for _, group in groups:
        for arm in "USG":
            job, content = group[arm]
            path = base / job["label"] / "request.json"
            if init and not path.exists():
                path.parent.mkdir(parents=True, exist_ok=True)
                with path.open("xb") as out:
                    out.write(content)
            assert path.read_bytes() == content
    return plan


def execute(base, groups, runtime, plain):
    java = Path(os.environ["JAVA_HOME"]) / "bin/java"
    manifest = verify_runtime(runtime, java, batch=True)
    original = read(base / "bodies.json")
    assert original["java"] == manifest["java"] and original["adapter"] == manifest["adapter"]
    assert original["hintSha256"] == manifest["engine"]["usvm-ts-pbt.jar"]
    assert original["node"] == sha(Path(read(base / "template.json")["nodeExecutable"]).read_bytes())
    current = dict(original)
    engine, cp = frozen_engine(plain, current)
    assert current == original

    def worker(batch):
        for _, group in batch:
            for arm in group:
                if arm == "P":
                    continue
                job, content = group[arm]
                folder = base / job["label"]
                if not (folder / "process.json").exists():
                    run(folder, job, content, java, engine, cp, runtime)
                print(inspect(base, job), flush=True)

    with ThreadPoolExecutor(max_workers=2) as pool:
        handles = [pool.submit(worker, groups[i::2]) for i in range(2)]
        for handle in handles:
            handle.result()


def analyze(base, trials, adapter=None):
    groups = list(candidates(base, trials))
    plan = planned(base, groups)
    assert len(plan["jobs"]) == 3 * len(groups)
    checks = load_checks(base)
    scopes = read(base / "scopes.json")["cases"]
    original, rerun, rows, dropped = [], [], [], []
    for before, group in groups:
        jobs = {a:group[a][0] for a in "USG"}
        jobs["P"] = group["P"]
        after = trial(base, adapter, checks, jobs, receipts=ROOT + "/receipts")
        assert before["P"] == after["P"]
        term = before["P"]["term"]
        seed = before["P"]["seed"]
        if not supported(after):
            dropped.append(dict(term=term,seed=seed))
            continue
        item = read(base / "subjects" / term / "case.json")
        at = scopes[term]["at"]
        x, y = [side_by_side(base, t, item, at, function_scope=False) for t in (before, after)]
        original.append(x)
        rerun.append(y)
        for a in "USG":
            r, q = before[a], after[a]
            old, new = x["branches"][a], y["branches"][a]
            rows.append(dict(term=term, project=item["project"], seed=seed, arm=a, status250=r["status"],
                             status1000=q["status"], strict250=r["strict"], strict1000=q["strict"],
                             checked250=r["checked"], checked1000=q["checked"],
                             unresolved250=r["unresolved"], unresolved1000=q.get("unresolved"),
                             unknownChecks250=r["unknown"], unknownChecks1000=q.get("unknown"),
                             n250=len(old), n1000=len(new), added=sorted(new-old), lost=sorted(old-new),
                             target250=x["hits"][a], target1000=y["hits"][a]))
    changes = {}
    for arm in "USG":
        sub = [r for r in rows if r["arm"] == arm]
        unknown = [r for r in sub if r["status250"] == "SOLVER_UNKNOWN"]
        changes[arm] = dict(initial=len(unknown), current=sum(r["status1000"] == "SOLVER_UNKNOWN" for r in sub),
                            nextStatus=dict(Counter(r["status1000"] or "NONE" for r in unknown)),
                            strictAfter=sum(r["strict1000"] for r in unknown),
                            becameUnknown=sum(r["status250"] != "SOLVER_UNKNOWN" and r["status1000"] == "SOLVER_UNKNOWN"
                                              for r in sub),
                            added=sum(len(r["added"]) for r in sub), lost=sum(len(r["lost"]) for r in sub))
    return dict(scheduled=len(groups), excluded=dropped, rows=rows, changes=changes,
                original=summarized(original), rerun=summarized(rerun))


def main():
    if not __debug__:
        raise ValueError("Run without -O")
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("base", "plain", "runtime", "adapter"):
        parser.add_argument(name, type=Path)
    parser.add_argument("stage", choices=("init", "run", "score"))
    args = parser.parse_args()
    base = args.base.resolve()
    trials = read(base / "trials.json")
    if args.stage == "score":
        result = analyze(base, trials, args.adapter)
        path = base / ROOT / "results.json"
        if path.exists():
            assert read(path) == result
        else:
            save(path, result)
        print(result["changes"])
        return
    groups = list(candidates(base, trials))
    plan = planned(base, groups, init=True)
    print(f"Frozen {len(plan['jobs'])} symbolic reruns at {NEW_LIMIT} ms", flush=True)
    if args.stage == "run":
        execute(base, groups, args.runtime.resolve(), args.plain.resolve())


if __name__ == "__main__":
    main()
