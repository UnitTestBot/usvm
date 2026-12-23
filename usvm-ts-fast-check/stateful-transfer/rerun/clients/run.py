"""Launch a prepared study with up to three CLI processes for #714 or one for #741."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
from tempfile import TemporaryDirectory
import threading
import time

import external
from study import CLASSES, STUDY, WAVES, save, sha


def verify(work, engine):
    pins = json.loads((work / "pins.json").read_bytes())
    manifest = (work / "jobs.jsonl").read_bytes()
    if not __debug__ or pins["study"] != STUDY or pins["classes"] != CLASSES or pins["jobs"] != sha(manifest):
        raise ValueError("Prepare a fresh workspace and use Python without -O")

    build = json.loads((work.parent / "build.json").read_bytes())
    assert build["default"] == "HINT"
    entries = (engine / "classpath").read_text().splitlines()
    assert len(entries) == len(set(entries)) and set(entries) == set(pins["libraries"])
    jars = []
    for name in entries:
        if name in build["updated"]:
            path = work.parent / "engine" / name
        elif (work / "libraries" / name).exists():
            path = work / "libraries" / name
        else:
            path = engine / "lib" / name
        assert sha(path.read_bytes()) == pins["libraries"][name], name
        jars.append(str(path))
    for name, digest in pins["frontend"].items():
        assert sha((engine / "frontend/dist" / name).read_bytes()) == digest, name
    for wave in WAVES:
        for name, digest in pins["adapters"][wave].items():
            assert sha((work / "adapters" / wave / name).read_bytes()) == digest, name
        assert sha((engine / "arithmetic/package-lock.json").read_bytes()) == pins["adapters"][wave]["package-lock.json"]
    assert (engine / "arithmetic/node_modules/fast-check/lib/fast-check.js").is_file()

    jobs = [json.loads(line) for line in manifest.splitlines()]
    experiment = pins.get("experiment", "four-arm")
    assert len(jobs) == {"four-arm": 240, "paired": 120, "external": 35}[experiment]
    assert all(job["panel"].startswith("paired/") == (experiment == "paired") for job in jobs)
    assert all((job["panel"] == "external") == (experiment == "external") for job in jobs)
    if experiment == "external":
        assert pins["external"] == external.ARCHIVE
        for name, digest in pins["imports"].items():
            assert sha((work / name).read_bytes()) == digest, name
    nodes = set()
    for job in jobs:
        request = (work / job["label"] / "request.json").read_bytes()
        assert sha(request) == job["sha256"]
        config = json.loads(request)
        nodes.add(config["nodeExecutable"])
        for source in config["configuration"]["inputExportRequest"]["sources"]:
            path = Path(config["sourceRoot"]) / source["module"]
            assert sha(path.read_bytes()) == source["sha256"], path
    node, = nodes
    return jobs, os.pathsep.join(jars), node, pins["libraries"]["usvm-ts-pbt.jar"]


def execute(job, work, engine, adapters, java, node, cp, hint, workers):
    folder = work / job["label"]
    request, artifact = folder / "request.json", folder / "campaign.json"
    if artifact.exists() or (folder / "stderr").exists():
        raise RuntimeError(f"Preserve unfinished attempt separately before resuming: {folder}")
    adapter = adapters / job["wave"]
    cmd = [java, "-Xmx1350m", f"-Dorg.usvm.ts.pbt.fastcheck.runtime={adapter}",
           f"-Djava.io.tmpdir={folder}", "-cp", cp, "org.usvm.ts.pbt.cli.FastCheckCliKt",
           "campaign-file", str(request), str(artifact)]
    env = dict(os.environ, TMPDIR=str(folder), ETS_IR_PROVIDER="ts-frontend",
               ETS_FRONTEND_DIR=str(engine / "frontend"))
    env.pop("ARKANALYZER_DIR", None)
    if Path(node).is_absolute():
        env["PATH"] = str(Path(node).parent) + os.pathsep + env["PATH"]

    print("Starting", job["label"], flush=True)
    started = time.monotonic()
    record = dict(job, workers=workers, hintSha256=hint, watchdog=False,
                  started=datetime.now(timezone.utc).isoformat(), exit=None)
    with (folder / "stderr").open("xb") as err:
        try:
            process = subprocess.Popen(cmd, cwd=engine, env=env, start_new_session=True,
                                       stdout=subprocess.DEVNULL, stderr=err)
            try:
                if job["panel"] == "external":
                    record["exit"] = external.observe(process, started, record)
                else:
                    record["exit"] = process.wait(timeout=28)
            except subprocess.TimeoutExpired:
                record["watchdog"] = True
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                record["exit"] = process.wait()
        except OSError as exc:
            record["error"] = str(exc)

    record["wallMs"] = round((time.monotonic() - started) * 1000)
    if artifact.is_file():
        data = artifact.read_bytes()
        record["campaignSha256"] = sha(data)
        try:
            result = json.loads(data)["result"]
            symbolic = result.get("symbolic") or {}
            diagnostics = (symbolic.get("edgeGuidance") or {}).get("diagnostics", [])
            selector = [d for d in diagnostics if d.startswith("Coverage selector:")]
            record.update(stop=result["stop"], symbolic=symbolic.get("status"), selector=selector)
        except (ValueError, KeyError, TypeError, AttributeError) as exc:
            record["error"] = str(exc)
    else:
        record.setdefault("error", "Missing artifact")
    save(folder / "process.json", record)
    print("Finished", job["label"], record["exit"], record.get("symbolic"),
          record.get("selector"), record.get("error", ""), flush=True)
    return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("engine", type=Path, help="Unpacked selector runtime with classpath and frontend")
    parser.add_argument("--workers", type=int, choices=[1, 2, 3])
    parser.add_argument("--wave", choices=list(WAVES))
    parser.add_argument("--limit", type=int, help="Maximum new attempts")
    parser.add_argument("--check", action="store_true", help="Only check files, no JVM or Node")
    args = parser.parse_args()
    work, engine = args.work.resolve(), args.engine.resolve()
    jobs, cp, node, hint = verify(work, engine)
    print("Verified", len(jobs), "requests, classpath, both adapters, frontend and HINT", hint, flush=True)
    if args.check:
        return
    pilot = jobs[0]["panel"] == "external"
    args.workers = args.workers or (1 if pilot else 3)
    if pilot and (args.workers != 1 or args.wave):
        raise SystemExit("Keep all #741 attempts sequential and in frozen order")
    if args.wave and jobs[0]["panel"].startswith("paired/"):
        raise SystemExit("Keep both paired adapters interleaved in frozen order")

    java = Path(os.environ["JAVA_HOME"]) / "bin/java" if "JAVA_HOME" in os.environ else shutil.which("java")
    if not java or not Path(java).is_file():
        raise SystemExit("Provide JAVA_HOME or put java on PATH")
    if subprocess.check_output([node, "--version"]).strip() != b"v22.23.1":
        raise SystemExit("Use Node v22.23.1")

    stop = threading.Event()
    for signum in (signal.SIGINT, signal.SIGTERM):
        signal.signal(signum, lambda *_: stop.set())
    pending = []
    for job in jobs:
        if args.wave and job["wave"] != args.wave:
            continue
        folder = work / job["label"]
        process = folder / "process.json"
        if not process.is_file():
            pending.append(job)
            continue
        old = json.loads(process.read_bytes())
        assert old["sha256"] == job["sha256"] and old["hintSha256"] == hint
        if "campaignSha256" in old:
            assert old["campaignSha256"] == sha((folder / "campaign.json").read_bytes())

    with TemporaryDirectory(dir=work) as temp:
        adapters = Path(temp) / "adapters"
        shutil.copytree(work / "adapters", adapters)
        for wave in WAVES:
            (adapters / wave / "node_modules").symlink_to(engine / "arithmetic/node_modules", target_is_directory=True)

        def start(job):
            if stop.is_set() or (work / "STOP").exists():
                return None
            return execute(job, work, engine, adapters, java, node, cp, hint, args.workers)

        with ThreadPoolExecutor(max_workers=args.workers) as pool:
            records = list(pool.map(start, pending[:args.limit]))
    attempted = [r for r in records if r]
    failed = [r["label"] for r in attempted if r.get("error") or r["watchdog"] or r["exit"] not in (0, 2)]
    print("New attempts", len(attempted), "abnormal", failed)
    if failed:
        raise SystemExit(2)


if __name__ == "__main__":
    main()
