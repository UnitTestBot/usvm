"""Fixed-budget breadth study. At most two JVMs and two direct Node controls. No latency claims."""
import argparse
import concurrent.futures
from datetime import datetime, timezone
from pathlib import Path
from random import Random
import json
import os
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
try:
    from ablation import controls
    from ablation.collect import frozen_engine, read, run, save, sha, transform, verify_runtime
finally:
    sys.path.pop(0)

SEEDS = [343172429, -1435519424, 1053063763]
ORDERS = ("USG", "SGU", "GUS", "GSU", "SUG", "UGS")


def serialized(value):
    return (json.dumps(value, sort_keys=True, indent=2, allow_nan=False) + "\n").encode()


def task(base, item, seed, arm):
    root = base / "subjects" / item["term"] / "source"
    for name, pin in item["pins"].items():
        assert not Path(name).is_absolute() and ".." not in Path(name).parts
        assert sha((root / name).read_bytes()) == pin
    if arm == "P":
        prop = item["property"]
        spec = dict(root=str(root), pins=item["pins"], domains=[p["domain"] for p in prop["inputs"]],
                    method=prop["predicate"], seed=seed, budget=18000, target=item["target"])
        return serialized(spec)

    req = read(base / "template.json")
    req.update(property=item["property"], sourceRoot=str(root))
    cfg = req["configuration"]
    cfg["seed"] = seed
    cfg["inputExportRequest"]["sources"] = [dict(module=name, sha256=digest) for name, digest in item["pins"].items()]
    assert req["prioritizeNativeReplay"] and req["skipKnownPbtInputs"] and req["statementCoverageFeedback"]
    assert cfg["timeoutMillis"] == 18000 and cfg["numRuns"] == 160 and "inputSampling" not in cfg
    return transform(serialized(req), arm)


def candidates(base, wave):
    paths = sorted((base / "subjects").glob("*/case.json"))
    accept = ("module",) if wave == "modules" else ("transfer", "numeric", "encoded")
    return [p for p in paths if read(p)["kind"] in accept]


def schedule(base, paths, seeds):
    items = [read(path) for path in paths]
    assert len({item["project"].lower() for item in items}) == len(items) > 0
    for n, seed in enumerate(seeds):
        order = list(range(len(items)))
        Random(806 + n).shuffle(order)
        for i in order:
            item = items[i]
            term = item["term"]
            assert Path(term).name == term and term not in ("", ".", "..")
            block = ORDERS[i % 6]
            block = block[n:] + block[:n]
            for pos, arm in enumerate("P" + block):
                content = task(base, item, seed, arm)
                row = dict(panel=item["kind"], project=item["project"], term=term, seed=seed, arm=arm,
                           label=f"runs/{term}/{seed}/{arm}", position=pos, requestSha256=sha(content),
                           caseSha256=sha(paths[i].read_bytes()))
                yield row, content


def direct(path, job, base, runtime, adapter, node):
    cmd = [node, base / "direct.cjs", adapter, path / "request.json", runtime / "runtime/arithmetic"]
    record = dict(job, started=datetime.now(timezone.utc).isoformat(), watchdog=False)
    start = time.monotonic()
    with (path / "stderr").open("xb") as err, (path / "result.json").open("xb") as output:
        try:
            proc = subprocess.run(cmd, stdout=output, stderr=err, timeout=40)
            record["exit"] = proc.returncode
        except subprocess.TimeoutExpired:
            record.update(watchdog=True, exit=None)
    record.update(wallMs=round(1000*(time.monotonic()-start), 3), finished=datetime.now(timezone.utc).isoformat(),
                  resultSha256=sha((path / "result.json").read_bytes()))
    save(path / "process.json", record)


def inspect(base, job):
    path = base / job["label"]
    proc = read(path / "process.json")
    assert all(proc[key] == value for key, value in job.items()) and sha((path / "request.json").read_bytes()) == job["requestSha256"]
    outcome = "MISSING"
    if job["arm"] == "P":
        assert proc["resultSha256"] == sha((path / "result.json").read_bytes())
        if proc["exit"] == 0:
            data = read(path / "result.json")
            assert data["seed"] == job["seed"] and data["budget"] == 18000
            outcome = f"calls={data['runs']}"
    elif proc.get("campaignSha256"):
        assert proc["campaignSha256"] == sha((path / "campaign.json").read_bytes())
        result = read(path / "campaign.json")["result"]
        outcome = result["stop"] + " " + str((result.get("symbolic") or {}).get("status"))
    return f"{job['label']} {proc['exit']} {proc['wallMs']} {outcome}"


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    for key in ("plain", "runtime", "base"):
        ap.add_argument(key, type=Path)
    ap.add_argument("wave", choices=("modules", "bodies"))
    ap.add_argument("stage", choices=("init", "run", "check"))
    ap.add_argument("--seeds", type=int, choices=[1, 2, 3], default=3)
    ap.add_argument("--lanes", type=int, choices=[1, 2], default=2)
    args = ap.parse_args()
    if not __debug__:
        raise ValueError("Run without -O")
    plain, runtime, base = (p.resolve() for p in (args.plain, args.runtime, args.base))
    java = Path(os.environ["JAVA_HOME"]) / "bin/java"
    manifest = verify_runtime(runtime, java, batch=True)
    node = read(base / "template.json")["nodeExecutable"]
    filenames = ["template.json", "guarded.cjs", "direct.cjs", "campaign_checks.py", "dependencies.json"]
    assert all(sha((base / name).read_bytes()) == v for name, v in read(base / "dependencies.json").items())
    plan = dict(hintSha256=manifest["engine"]["usvm-ts-pbt.jar"], adapter=manifest["adapter"], java=manifest["java"],
                node=sha(Path(node).read_bytes()), pins={name:sha((base / name).read_bytes()) for name in filenames},
                wave=args.wave, seeds=SEEDS[:args.seeds], lanes=args.lanes, batch=True)
    engine, cp = frozen_engine(plain, plan)
    adapter = engine / "arithmetic"
    pairs = list(schedule(base, candidates(base, args.wave), plan["seeds"]))
    plan["jobs"] = [job for job, _ in pairs]
    path = base / (args.wave + ".json")
    if args.stage == "init":
        save(path, plan)
        for job, content in pairs:
            folder = base / job["label"]
            folder.mkdir(parents=True)
            (folder / "request.json").write_bytes(content)
        print("Frozen:", len(pairs), "runs")
        return
    assert read(path) == plan

    def worker(group):
        for job, data in group:
            folder = base / job["label"]
            assert (folder / "request.json").read_bytes() == data
            if not (folder / "process.json").exists():
                if (base / "STOP").exists():
                    return
                if job["arm"] == "P":
                    direct(folder, job, base, runtime, adapter, node)
                else:
                    run(folder, job, data, java, engine, cp, runtime)
            print(inspect(base, job), flush=True)

    if args.stage == "run":
        blocks = [pairs[i:i+4] for i in range(0, len(pairs), 4)]
        lanes = args.lanes
        with concurrent.futures.ThreadPoolExecutor(max_workers=2*lanes) as pool:
            handles = []
            for lane in range(lanes):
                members = blocks[lane::lanes]
                handles.append(pool.submit(worker, [b[0] for b in members]))
                handles.append(pool.submit(worker, [item for b in members for item in b[1:]]))
            for handle in handles:
                handle.result()
        if (base / "STOP").exists():
            return
    for job, _ in pairs:
        msg = inspect(base, job)
        if args.stage == "check":
            print(msg)
    print("Verified", len(pairs), flush=True)


if __name__ == "__main__":
    main()
