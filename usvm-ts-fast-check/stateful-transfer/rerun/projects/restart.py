"""Separate, post-hoc restart experiment. Never extend the observations in the original campaigns."""
import argparse
from collections import Counter
from datetime import datetime, timezone
import json
from pathlib import Path
import subprocess
import time

from launch import read, save, sha
from compare import supported

COUNT = 100_000
ALLOWANCE = 2_000
INCOMPLETE = {"SOLVER_UNKNOWN", "ENGINE_FAILURE"}


def eligible(g):
    return (g["stop"] == "COMPLETED" and g["status"] in INCOMPLETE
            and g["wallMs"] + ALLOWANCE <= 18_000 and g["prefixSize"] == 160 and g["checked"])


def driver(base):
    data = (base / "direct.cjs").read_bytes()
    edits = [(b"numRuns: 1_000_000_000", b"numRuns: 100_000"),
             (b"assert.equal(details.interrupted, true);",
              b"assert.equal(details.interrupted, false);\nassert.equal(runs, 100_000);")]
    for old, new in edits:
        assert data.count(old) == 1
        data = data.replace(old, new)
    return data


def run_one(base, t, script, adapter, runtime):
    p = t["P"]
    path = base / p["label"] / "request.json"
    assert sha(path.read_bytes()) == p["requestSha256"]
    node = Path(read(base / "template.json")["nodeExecutable"])
    cmd = [node, script, adapter, path, runtime / "runtime/arithmetic"]
    evidence = dict(started=datetime.now(timezone.utc).isoformat(), request=p["requestSha256"],
                    driverSha256=sha(script.read_bytes()), count=COUNT, timeoutMs=ALLOWANCE)
    start = time.monotonic()
    try:
        run = subprocess.run(cmd, capture_output=True, timeout=ALLOWANCE / 1000)
        elapsed = 1000 * (time.monotonic() - start)
        data = json.loads(run.stdout) if run.returncode == 0 else None
        evidence.update(exit=run.returncode, output=data, stderr=run.stderr.decode(errors="replace"))
    except subprocess.TimeoutExpired:
        elapsed = 1000 * (time.monotonic() - start)
        evidence.update(exit=None, output=None, stderr="timeout")
    evidence["wallMs"] = round(elapsed, 3)
    return evidence


def validate(base, t, saved, script_sha):
    p = t["P"]
    assert saved["driverSha256"] == script_sha and saved["request"] == p["requestSha256"]
    assert saved["timeoutMs"] == ALLOWANCE and saved["count"] == COUNT and saved["wallMs"] > 0
    if saved["exit"] != 0 or saved["wallMs"] > ALLOWANCE:
        return None
    repeat = saved["output"]
    original = read(base / p["label"] / "result.json")
    assert original["runs"] >= repeat["runs"] == COUNT and repeat["expired"] == 0
    for field in ("seed", "node", "fastCheck", "typescript", "conditions", "digest", "prefix"):
        assert repeat[field] == original[field]
    first = [e for e in original["discoveries"] if e["index"] <= COUNT]
    strip = lambda e: {k: v for k, v in e.items() if k != "at"}
    assert [strip(e) for e in first] == [strip(e) for e in repeat["discoveries"]]
    # Every discovery must match a witness with a prior independent original/instrumented receipt.
    assert sorted({v for e in first for v in e["branches"]}) == repeat["branches"]
    assert repeat["targetAt"] == next((e["at"] for e in repeat["discoveries"] if e["hit"]), None)
    assert 0 <= repeat["ready"] <= repeat["lastAt"] <= repeat["finish"] <= ALLOWANCE
    return repeat


def analyze(base, summary, trials, *, adapter=None, runtime=None):
    assert (adapter is None) == (runtime is None)
    script = base / "restart.cjs"
    expected = driver(base)
    if adapter and not script.exists():
        script.write_bytes(expected)
    assert script.read_bytes() == expected
    plan = read(base / "bodies.json")
    if adapter:
        node = Path(read(base / "template.json")["nodeExecutable"])
        assert sha(node.read_bytes()) == plan["node"]
        assert read(runtime / "runtime.json")["adapter"] == plan["adapter"]

    trials = [t for t in trials if supported(t)]
    observations = []
    assert len(trials) == len(summary["rows"])
    for source, t in zip(summary["rows"], trials):
        p, g = t["P"], t["G"]
        key = source["term"], source["seed"]
        assert key == (g["term"], g["seed"]) == (p["term"], p["seed"])
        if not eligible(g):
            continue
        path = base / "restarts" / g["term"] / f"{g['seed']}.json"
        if adapter and not path.exists():
            path.parent.mkdir(exist_ok=True, parents=True)
            record = run_one(base, t, script, adapter, runtime)
            save(path, record)
            print(*key, record["exit"], record["wallMs"], flush=True)
        saved = read(path)
        output = validate(base, t, saved, sha(expected))
        combined = g["wallMs"] + saved["wallMs"]
        edges = set(source["branches"]["G"])
        baseline = set(source["branches"]["P"])
        hits = source["hits"]
        new, target = set(), False
        if output:
            assert combined <= 18_000
            new = (set(output["branches"]) & baseline) - edges
            target = source["conditional"] and output["targetAt"] is not None and not hits["G"]
        observations.append(dict(project=g["project"], term=g["term"], seed=g["seed"], status=g["status"],
                                 success=bool(output), wallMs=saved["wallMs"], sumMs=round(combined, 3),
                                 added=sorted(new), goal=target, remaining=sorted(baseline-edges-new)))
    complete = [r for r in observations if r["success"]]
    plus, target = sum(len(r["added"]) for r in complete), sum(r["goal"] for r in complete)
    gap = summary["main"]["pairs"]["G-P"]
    assert plus <= gap["missed"] and target <= gap["targetsLost"]
    return dict(count=COUNT, limit=ALLOWANCE, postHoc=True, eligible=len(observations), success=len(complete),
                projects=len({r["term"] for r in observations}), status=dict(Counter(r["status"] for r in observations)),
                added=plus, goals=target, remaining=gap["missed"]-plus, remainingGoals=gap["targetsLost"]-target,
                restoredPairs=sum(bool(r["added"]) for r in observations),
                maxSum=max((r["sumMs"] for r in complete), default=None), observations=observations)


def main():
    if not __debug__:
        raise ValueError("Run without -O")
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("base", "adapter", "runtime"):
        parser.add_argument(arg, type=Path)
    args = parser.parse_args()
    base = args.base.resolve()
    result = analyze(base, read(base / "results.json"), read(base / "trials.json"),
                     adapter=args.adapter, runtime=args.runtime)
    out = base / "restart.json"
    if out.exists():
        assert read(out) == result
    else:
        save(out, result)
    print({k:v for k,v in result.items() if k != "observations"})


if __name__ == "__main__":
    main()
