"""Sequential #785 CLI runner. Resume skips recorded attempts, including incomplete ones."""
import argparse
import json
import os
import shutil
import signal
import subprocess
import time
from pathlib import Path

from frozen import ARCHIVE, save, sha

WATCHDOG = 40
BUSY = {"java", "node", "kotlinc", "gradle", "javac", "npm", "vite", "tsc", "clang"}


def verify(work, engine):
    pins = json.loads((work / "pins.json").read_bytes())
    data = (work / "jobs.jsonl").read_bytes()
    if not __debug__ or pins["archive"] != ARCHIVE or pins["jobs"] != sha(data):
        raise ValueError("Run prepare.py first, use unmodified inputs and Python without -O")
    jobs = [json.loads(line) for line in data.splitlines()]
    entries = (engine / "classpath").read_text().splitlines()
    assert len(entries) == len(set(entries)) and set(entries) == set(pins["libraries"])
    build = json.loads((work.parent / "build.json").read_bytes())
    assert build["default"] == "HINT"
    assert set(build["base"]) == set(build["updated"])
    changed = {key for key, value in build["base"].items() if build["updated"][key] != value}
    assert changed == {"usvm-ts-pbt.jar"}
    assert all(pins["libraries"][name] == digest for name, digest in build["base"].items())

    jars = []
    for name in entries:
        jar = work / "libraries" / name
        if not jar.exists():
            jar = engine / "lib" / name
        expected = pins["libraries"][name]
        if name in changed:
            jar = work.parent / "engine" / name
            expected = build["updated"][name]
        assert sha(jar.read_bytes()) == expected, jar
        jars.append(str(jar))

    for key, folder in [("adapter", engine / "arithmetic"), ("frontend", engine / "frontend/dist")]:
        for name, digest in pins[key].items():
            assert sha((folder / name).read_bytes()) == digest, name
    for job in jobs:
        folder = work / job["label"]
        assert folder / "campaign.json" == Path(job["campaign"])
        path = folder / "request.json"
        assert path == Path(job["request"]) and sha(path.read_bytes()) == job["sha256"]
        request = json.loads(path.read_bytes())
        for source in request["configuration"]["inputExportRequest"]["sources"]:
            f = Path(request["sourceRoot"]) / source["module"]
            assert sha(f.read_bytes()) == source["sha256"]

    return jobs, os.pathsep.join(jars), build["updated"]["usvm-ts-pbt.jar"]


def load_sample(owner):
    """Match the original CPU flag threshold, excluding the active process tree."""
    output = subprocess.run(["ps", "-A", "-o", "pid=,ppid=,pcpu=,comm="],
                            text=True, capture_output=True, check=False)
    if output.returncode:
        return None
    processes = {}
    for line in output.stdout.splitlines():
        fields = line.split(maxsplit=3)
        if len(fields) == 4:
            pid, parent, cpu, name = fields
            processes[int(pid)] = (int(parent), float(cpu.replace(",", ".")), Path(name).name)

    def owned(pid):
        while pid in processes and pid > 1:
            if pid == owner:
                return True
            pid = processes[pid][0]
        return False

    others = [(cpu, name) for pid, (_, cpu, name) in processes.items() if cpu >= 8 and not owned(pid)]
    return sum(cpu for cpu, _ in others) >= 300 or any(name in BUSY for _, name in others)


def execute(job, engine, cp, java, hint, *, selector=None):
    artifact = Path(job["campaign"])
    folder = artifact.parent
    if artifact.exists() or (folder / "stderr").exists():
        raise RuntimeError(f"Unfinished attempt in {folder}. Retain separately before resuming.")
    command = [java, "-Xmx1350m", f"-Dorg.usvm.ts.pbt.fastcheck.runtime={engine / 'arithmetic'}",
               f"-Djava.io.tmpdir={folder}", "-cp", cp, "org.usvm.ts.pbt.cli.FastCheckCliKt",
               "campaign-file", job["request"], str(artifact)]
    if selector is not None:
        assert selector in ("MIX", "HINT")
        command.insert(1, f"-Dusvm.pbt.selector={selector}")
    env = dict(os.environ, TMPDIR=str(folder), ETS_IR_PROVIDER="ts-frontend",
               ETS_FRONTEND_DIR=str(engine / "frontend"))
    env.pop("ARKANALYZER_DIR", None)
    node = json.loads(Path(job["request"]).read_bytes())["nodeExecutable"]
    if Path(node).is_absolute():
        env["PATH"] = str(Path(node).parent) + os.pathsep + env["PATH"]

    samples = flags = unavailable = 0
    expired = False
    started = time.monotonic()
    with (folder / "stderr").open("xb") as err:
        proc = subprocess.Popen(command, cwd=engine, env=env, stdout=subprocess.DEVNULL, stderr=err,
                                start_new_session=True)
        while proc.poll() is None:
            flag = load_sample(proc.pid)
            samples += 1
            flags += int(flag is True)
            unavailable += int(flag is None)
            remaining = WATCHDOG - (time.monotonic() - started)
            if remaining <= 0:
                expired = True
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                proc.wait()
                break
            try:
                proc.wait(timeout=min(remaining, 0.75))
            except subprocess.TimeoutExpired:
                pass

    result = dict(job, hintSha256=hint, exit=proc.returncode, watchdog=expired, flags=flags, samples=samples,
                  loadUnavailable=unavailable, wallMs=round((time.monotonic() - started) * 1000))
    if artifact.is_file():
        data = artifact.read_bytes()
        result["campaignSha256"] = sha(data)
        try:
            item = json.loads(data)["result"]
            symbolic = item.get("symbolic") or {}
            guidance = symbolic.get("edgeGuidance") or {}
            result["status"] = symbolic.get("status")
            result["selector"] = [s for s in guidance.get("diagnostics", []) if "Coverage selector:" in s]
        except (ValueError, TypeError, KeyError, AttributeError) as exc:
            result["artifactError"] = str(exc)
    save(folder / "process.json", result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("engine", type=Path)
    parser.add_argument("--limit", type=int, help="Run at most this many new jobs")
    parser.add_argument("--check", action="store_true", help="Only verify pins. No JVM or Node subprocess.")
    parser.add_argument("--keep-going", action="store_true", help="Continue after a missing artifact or abnormal exit")
    args = parser.parse_args()
    work, engine = args.work.resolve(), args.engine.resolve()
    jobs, cp, hint = verify(work, engine)
    print("HINT usvm-ts-pbt.jar", hint, flush=True)
    print("Verified pinned sources, requests, adapters, frontend and JARs for", len(jobs), "jobs", flush=True)
    if args.check:
        return

    java = Path(os.environ["JAVA_HOME"]) / "bin/java" if "JAVA_HOME" in os.environ else shutil.which("java")
    if not java or not Path(java).is_file():
        raise SystemExit("Provide JAVA_HOME or put java on PATH")
    node = json.loads(Path(jobs[0]["request"]).read_bytes())["nodeExecutable"]
    if subprocess.check_output([node, "--version"]).strip() != b"v22.23.1":
        raise SystemExit("Use Node v22.23.1 to match #785")

    stopping = False

    def stop_after_job(*_):
        nonlocal stopping
        stopping = True

    signal.signal(signal.SIGINT, stop_after_job)
    signal.signal(signal.SIGTERM, stop_after_job)
    count = 0
    failed = []
    for index, job in enumerate(jobs, start=1):
        if stopping or (work / "STOP").exists() or args.limit is not None and count >= args.limit:
            break
        process = work / job["label"] / "process.json"
        if process.exists():
            previous = json.loads(process.read_bytes())
            assert previous["hintSha256"] == hint
            assert previous["sha256"] == job["sha256"] and previous["label"] == job["label"]
            if "campaignSha256" in previous:
                assert previous["campaignSha256"] == sha(Path(job["campaign"]).read_bytes())
            continue
        print(f"{index}/{len(jobs)} {job['label']}", flush=True)
        result = execute(job, engine, cp, java, hint)
        count += 1
        print(f"exit={result['exit']} elapsed={result['wallMs']}ms flags={result['flags']}", flush=True)
        if job["arm"] == "G":
            print("Selector diagnostics:", result.get("selector"), flush=True)
        abnormal = (result["exit"] not in (0, 2) or result["watchdog"] or
                    "campaignSha256" not in result or "artifactError" in result)
        if abnormal:
            failed.append(job["label"])
            if not args.keep_going:
                break
    print("New attempts:", count, "abnormal:", failed)
    if failed:
        raise SystemExit(2)


if __name__ == "__main__":
    main()
