"""Preplanned repeated controls for every supported project/seed with an earlier unknown."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from itertools import permutations
import json
import os
from pathlib import Path
import time

import admission
import audit
import launch
import restart
import retest
from launch import read, save, serialized, sha

ROOT = "limits-v2"
LIMITS = (250, 1000, 2000)
ORDERS = list(permutations(LIMITS))
BUDGET_MS = 18_000
NS_PER_MS = 1_000_000


def schedule(bases, *, init=False):
    blocks = []
    for base, count in zip(bases, (21, 3)):
        groups = list(retest.candidates(base, read(base / "trials.json")))
        assert len(groups) == count
        assert (base / "restart.cjs").read_bytes() == restart.driver(base)
        planned = []
        for original, old in groups:
            index = len(blocks)
            order = ORDERS[index % len(ORDERS)]
            jobs = []
            for limit in order:
                for arm in old:
                    if arm == "P":
                        continue
                    before, raw = old[arm]
                    request = dict(json.loads(raw), solverTimeoutMillis=limit)
                    data = serialized(request)
                    old_label = before["label"].split("/", 1)[1]
                    label = f"{ROOT}/{limit}/{old_label}"
                    job = dict(before, label=label, requestSha256=sha(data), solverTimeoutMillis=limit,
                               block=index, lane=index % 2, period=order.index(limit))
                    jobs.append((job, data))
                    planned.append(job)

            blocks.append((base, original, jobs))

        plan = dict(jobs=planned, budgetMs=BUDGET_MS, lanes=2, original=sha((base / "trials.json").read_bytes()),
                    limits=list(LIMITS), reserveMs=restart.ALLOWANCE, restartInputs=restart.COUNT,
                    eligibleStatuses=sorted(restart.INCOMPLETE), restartSha256=sha(restart.driver(base)),
                    launcherSha256=sha(Path(__file__).read_bytes()))
        path = base / ROOT / "plan.json"
        if init and not path.exists():
            path.parent.mkdir(exist_ok=True)
            save(path, plan)
        assert read(path) == plan

    assert len(blocks) == 24
    for base, _, jobs in blocks:
        for job, data in jobs:
            request = base / job["label"] / "request.json"
            if init and not request.exists():
                request.parent.mkdir(exist_ok=True, parents=True)
                with request.open("xb") as stream:
                    stream.write(data)
            assert request.read_bytes() == data
    return blocks


def decision(base, job, record, checks):
    path = base / job["label"]
    if not record.get("campaignSha256"):
        return dict(status="MISSING", stop="MISSING", prefixSize=0)
    campaign = read(path / "campaign.json")
    row = dict(job)
    admission.groups_for(checks, row, read(path / "request.json"), campaign)
    return {k:row[k] for k in ("status", "stop", "prefixSize")}


def eligible(state, elapsed_ns):
    return (state["stop"] == "COMPLETED" and state["status"] in restart.INCOMPLETE
            and state["prefixSize"] == 160 and elapsed_ns <= (BUDGET_MS - restart.ALLOWANCE) * NS_PER_MS)


def execute(bases, blocks, runtime, plain):
    java = Path(os.environ["JAVA_HOME"]) / "bin/java"
    manifest = launch.verify_runtime(runtime, java, batch=True)
    checks = {base:audit.load_checks(base) for base in bases}
    for base in bases:
        original = read(base / "bodies.json")
        assert original["java"] == manifest["java"] and original["adapter"] == manifest["adapter"]
        assert original["hintSha256"] == manifest["engine"]["usvm-ts-pbt.jar"]
        assert original["node"] == sha(Path(read(base / "template.json")["nodeExecutable"]).read_bytes())
        current = dict(original)
        engine, cp = launch.frozen_engine(plain, current)
        assert current == original
    adapter = engine / "arithmetic"

    def worker(batch):
        for base, original, jobs in batch:
            for job, data in jobs:
                folder = base / job["label"]
                clock = folder / "clock.json"
                if clock.exists():
                    launch.inspect(base, job)
                    continue
                if (base / ROOT / "STOP").exists():
                    return

                assert not (folder / "process.json").exists(), "Cannot reconstruct a missing joint clock"
                start = time.monotonic_ns()
                proc = launch.run(folder, job, data, java, engine, cp, runtime)
                returned = time.monotonic_ns()
                state = decision(base, job, proc, checks[base])
                ready = time.monotonic_ns()
                extra = None
                if job["arm"] == "G" and eligible(state, ready - start):
                    extra = restart.run_one(base, original, base / "restart.cjs", adapter, runtime)
                end = time.monotonic_ns()

                save(clock, dict(request=job["requestSha256"], process=sha((folder / "process.json").read_bytes()),
                                 state=state, startNs=start, returnedNs=returned-start, decisionNs=ready-start,
                                 elapsedNs=end-start, fallback=extra))
                print(launch.inspect(base, job), "fallback", extra and extra["exit"], flush=True)
                if not proc.get("campaignSha256") and job["block"] < 2:
                    raise RuntimeError("No campaign at startup, inspect stderr")

    with ThreadPoolExecutor(max_workers=2) as pool:
        workers = [pool.submit(worker, blocks[i::2]) for i in range(2)]
        for future in workers:
            future.result()


def main():
    if not __debug__:
        raise ValueError("Run without -O")
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("base", "extra", "runtime", "plain"):
        parser.add_argument(name, type=Path)
    parser.add_argument("stage", choices=("init", "run"))
    args = parser.parse_args()
    bases = [args.base.resolve(), args.extra.resolve()]
    blocks = schedule(bases, init=args.stage == "init")
    print("Frozen", len(blocks), "blocks,", sum(len(jobs) for _, _, jobs in blocks), "requests", flush=True)

    if args.stage == "run":
        execute(bases, blocks, args.runtime.resolve(), args.plain.resolve())


if __name__ == "__main__":
    main()
