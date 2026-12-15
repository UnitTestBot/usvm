"""Isolated paired timings for MIX and HINT under one fixed replay configuration."""
import argparse
import os
from pathlib import Path
import shutil
import signal
import subprocess
from threading import Timer
import time

from run import CODE, HERE, JACODB, check, command, configure_node, digest, read, require, save


POLICIES = ("MIX", "HINT")
NAMES = ("events", "shifts", "clips")
SEEDS = (806311, 806321, 806331)
BUDGET = 15000


def schedule():
    for i, seed in enumerate(SEEDS):
        for j, name in enumerate(NAMES):
            order = POLICIES if (i + j) % 2 == 0 else POLICIES[::-1]
            for policy in order:
                yield dict(name=name, seed=seed, policy=policy)


def configure():
    paths = {}
    for key in ("USVM_RUNTIME", "ETS_FRONTEND_DIR", "JAVA_HOME"):
        require(os.environ.get(key), f"Set {key} first")
        paths[key] = Path(os.environ[key]).resolve(strict=True)
    return paths


def validate(plan, out):
    require(plan["jobs"] == list(schedule()), "Unexpected paired schedule")
    require(plan["budget"] == BUDGET and plan["prefix"] == 160, "Wrong budget or prefix")
    configure_node(plan["node"])
    pins = plan["runtime"]
    paths = configure()
    check(paths["JAVA_HOME"] / "bin/java", pins["java"])
    runtime = paths["USVM_RUNTIME"]
    frontend = paths["ETS_FRONTEND_DIR"] / "dist"
    for label, root in (("engine", out / "engine"), ("libraries", runtime / "lib"),
                        ("adapter", runtime / "arithmetic/dist/src"),
                        ("frontend", frontend), ("declarations", frontend)):
        for name, expected in pins[label].items():
            check(root / name, expected)
    for name, expected in plan["code"].items():
        check(CODE / name, expected)
    return paths


def prepare(out, reference, *, prioritize):
    require(reference is not None, "Supply the original directions archive with --reference")
    require(not out.exists(), "Use a fresh directory, separate from the primary #806 series")
    require(os.environ.get("USVM_ENGINE"), "Set USVM_ENGINE to the HINT runtime")
    engine = Path(os.environ["USVM_ENGINE"]).resolve(strict=True)
    build = read(engine.parent / "build.json")
    original = read(reference / "native/plan.json")
    concrete = read(reference / "concrete/plan.json")
    pins = read(reference / "runtime.json")
    require(original["runtime"] == pins, "Reference runtime mismatch")
    require(build["default"] == "HINT", "Expected the HINT build with MIX switch")
    require(build["base"] == {k: v for k, v in pins["engine"].items() if k != JACODB},
            "Build base differs from reference")
    updated = build["updated"]
    changes = {k for k in updated if updated[k] != build["base"].get(k)}
    require(updated.keys() == build["base"].keys() and changes == {"usvm-ts-pbt.jar"},
            "Expected only the selector build to differ")
    pins["engine"].update(updated)

    templates = {}
    for name in NAMES:
        variants = []
        for seed in SEEDS:
            request = read(reference / "native" / name / str(seed) / "G/request.json")
            for key in ("sourceRoot", "nodeExecutable", "externalDeadlineEpochMillis"):
                del request[key]
            require(request["configuration"].pop("seed") == seed, "Wrong reference seed")
            require(request["mode"] == "COVERAGE_FEEDBACK" and request["statementCoverageFeedback"],
                    "Expected guided requests")
            require(not request["prioritizeNativeReplay"] and not request["skipKnownPbtInputs"],
                    "Unexpected primary settings")
            request.update(prioritizeNativeReplay=prioritize, skipKnownPbtInputs=prioritize)
            variants.append(request)
        require(all(v == variants[0] for v in variants), f"Inconsistent reference requests for {name}")
        templates[name] = variants[0]

    plan = dict(jobs=list(schedule()), budget=original["budget"], prefix=original["prefix"],
                programs={name: original["programs"][name] for name in NAMES}, templates=templates,
                code={**original["code"], **concrete["code"]}, runtime=pins, node=original["node"],
                fc=concrete["fc"], ts=concrete["ts"], driver=digest(HERE / "latency.py"),
                prioritize=prioritize, reference=digest(reference / "native/plan.json"))
    out.mkdir(parents=True)
    (out / "engine").mkdir()
    for file, expected in pins["engine"].items():
        origin = engine / file
        if file == JACODB and not origin.is_file():
            origin = reference.parent / "continuation/engine" / file
        check(origin, expected)
        shutil.copyfile(origin, out / "engine" / file)
    validate(plan, out)
    save(out / "plan.json", plan)
    print("Plan frozen for", len(plan["jobs"]), "runs", digest(out / "plan.json"), flush=True)


def sample():
    table = subprocess.check_output(["ps", "-Ao", "pcpu=,comm="], text=True)
    active = []
    for line in table.splitlines():
        fields = line.split(maxsplit=1)
        if len(fields) != 2:
            continue
        cpu, name = float(fields[0].replace(",", ".")), Path(fields[1]).name
        if cpu >= 8 and name in ("java", "node", "gradle", "clang", "kotlinc"):
            active.append(dict(cpu=cpu, name=name))
    return active


def run_job(out, plan, paths, job):
    name, seed, policy = job["name"], job["seed"], job["policy"]
    folder = out / name / str(seed) / policy
    clock = folder / "clock.json"
    if clock.exists():
        row = read(clock)
        require(all(row[k] == v for k, v in job.items()), f"Wrong saved run at {folder}")
        return row

    before = sample()
    started = time.monotonic_ns()
    epoch = time.time_ns() // 1_000_000
    src = folder / "src"
    src.mkdir(parents=True)
    for module, body in plan["programs"][name].items():
        (src / module).write_text(body, encoding="utf-8")
    template = plan["templates"][name]
    request = dict(template, sourceRoot=str(src), nodeExecutable=shutil.which("node"),
                   configuration=dict(template["configuration"], seed=seed),
                   externalDeadlineEpochMillis=epoch + BUDGET - 150)
    save(folder / "request.json", request)
    result = folder / "campaign.json"
    runtime = paths["USVM_RUNTIME"]
    cp = os.pathsep.join([str(out / "engine/*"), str(runtime / "lib/*")])
    selector = "-Dusvm.pbt.selector=" + policy
    args = [paths["JAVA_HOME"] / "bin/java", "-Xmx1350m", selector,
            f"-Dorg.usvm.ts.pbt.fastcheck.runtime={runtime / 'arithmetic'}", f"-Djava.io.tmpdir={folder}",
            "-cp", cp, "org.usvm.ts.pbt.cli.FastCheckCliKt", "campaign-file", folder / "request.json", result]
    env = dict(os.environ, TMPDIR=str(folder), ETS_IR_PROVIDER="ts-frontend",
               ETS_FRONTEND_DIR=str(paths["ETS_FRONTEND_DIR"]))
    expired = False

    def expire():
        nonlocal expired
        if proc.poll() is None:
            expired = True
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass

    with (folder / "stderr").open("xb") as stderr:
        proc = subprocess.Popen(args, cwd=runtime, stdout=subprocess.DEVNULL, stderr=stderr,
                                env=env, start_new_session=True)
        # Blocking wait avoids poll interval quantisation in paired timings.
        timer = Timer(BUDGET / 1000 + 4, expire)
        timer.start()
        try:
            proc.wait()
        finally:
            timer.cancel()

    wall = (time.monotonic_ns() - started) / 1_000_000
    after = sample()
    record = dict(**job, arm="G", selector=selector, epoch=epoch, wall=wall, code=proc.returncode,
                  watchdog=expired, request=digest(folder / "request.json"), before=before, after=after,
                  hash=digest(result) if result.is_file() else None)
    if result.is_file():
        try:
            record["elapsed"] = read(result)["result"]["elapsedMillis"]
        except (ValueError, KeyError, TypeError) as exc:
            record["artifactError"] = str(exc)
    save(clock, record)
    print(name, seed, policy, "exit", proc.returncode, "wall", round(wall), flush=True)
    return record


def collect(out):
    path = out / "plan.json"
    plan = read(path)
    check(HERE / "latency.py", plan["driver"])
    paths = validate(plan, out)
    frozen = digest(path)
    require(not (out / "finish.json").exists(), "Collection is complete, run analyze")
    logs = [run_job(out, plan, paths, job) for job in plan["jobs"]]
    check(path, frozen)
    validate(plan, out)
    save(out / "finish.json", dict(plan=frozen, logs=logs))


def analyze(out):
    from latency_report import report
    plan = read(out / "plan.json")
    require(plan["jobs"] == list(schedule()), "Wrong pair order")
    configure_node(plan["node"])
    command("node", HERE / "latency.cjs", out, output=out / "measurements.json")
    report(out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=("plan", "collect", "analyze", "all"))
    parser.add_argument("out", type=Path)
    parser.add_argument("--reference", type=Path)
    parser.add_argument("--original-replay", action="store_true",
                        help="Keep the original #806 settings in both arms when preparing the plan")
    args = parser.parse_args()
    out = args.out.resolve()
    if args.stage in ("plan", "all"):
        prepare(out, args.reference, prioritize=not args.original_replay)
    if args.stage in ("collect", "all"):
        collect(out)
    if args.stage in ("analyze", "all"):
        analyze(out)


if __name__ == "__main__":
    main()
