"""Compare two HINT runtimes on identical frozen, admitted-only property campaigns."""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import signal
import subprocess
import time

from install_batch import COVERAGE_FILES, EXECUTE, check_runtime, sha


FLAG = "USVM_BATCH_ADMITTED_COVERAGE"
ARMS = ("original", "candidate")
CLIENTS = ("algorithms-sentinel", "automovie-roots")
N = 160


def read(path):
    return json.loads(path.read_bytes())


def save(path, data):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(data, stream, indent=2, allow_nan=False)
        stream.write("\n")


def digest(data):
    return sha(json.dumps(data, sort_keys=True, separators=(",", ":")).encode())


def verify_runtime(root, java, *, batch):
    manifest = read(root / "runtime.json")
    build = read(root / "build.json")
    adapter = check_runtime(root, manifest)
    if build["default"] != "HINT" or sha(java.read_bytes()) != manifest["java"]:
        raise ValueError(f"Expected pinned Java and HINT in {root}")
    if (FLAG.encode() in adapter[EXECUTE]) != batch:
        raise ValueError(f"Unexpected batch support in {root}")
    for group, folder in (("engine", "engine"), ("libraries", "runtime/lib")):
        if {f.name for f in (root / folder).glob("*.jar")} != set(manifest[group]):
            raise ValueError(f"Unexpected JVM classpath in {root / folder}")
    return manifest


def prepare(roots, java):
    base, new = [verify_runtime(roots[arm], java, batch=arm == "candidate") for arm in ARMS]
    if dict(new, adapter=base["adapter"]) != base or new["adapter"].keys() != base["adapter"].keys():
        raise ValueError("Engine, frontend, libraries and adapter file names must agree")
    changed = {k for k, v in base["adapter"].items() if v != new["adapter"][k]}
    if not changed <= COVERAGE_FILES or EXECUTE not in changed:
        raise ValueError(f"Unexpected adapter changes: {sorted(changed)}")
    return dict(changed=sorted(changed), hintSha256=base["engine"]["usvm-ts-pbt.jar"],
                runtimeSha256={arm: sha((root / "runtime.json").read_bytes()) for arm, root in roots.items()})


def requests(plain, panel, terms, seed):
    directory = plain / panel
    manifest = (directory / "jobs.jsonl").read_bytes()
    if sha(manifest) != read(directory / "pins.json")["jobs"]:
        raise ValueError("Frozen job manifest changed")
    jobs = [json.loads(line) for line in manifest.splitlines()]
    for term in terms:
        job, = [j for j in jobs if j["arm"] == "G" and j["term"] == term and j["seed"] == seed]
        data = (directory / job["label"] / "request.json").read_bytes()
        req = json.loads(data)
        cfg = req["configuration"]
        valid = (sha(data) == job["sha256"] and req["mode"] == "COVERAGE_FEEDBACK"
                 and req["statementCoverageFeedback"] and cfg["coverageRequest"]["admittedOnly"]
                 and cfg["seed"] == seed and cfg["numRuns"] == N and "inputSampling" not in cfg
                 and "generator" not in req["property"] and req["pbtAllocationMillis"] == 6000
                 and cfg["timeoutMillis"] == 18000)
        if not valid:
            raise ValueError(f"Not a pinned plain HINT request: {job['label']}")
        for spec in cfg["inputExportRequest"]["sources"]:
            source = Path(req["sourceRoot"]) / spec["module"]
            if sha(source.read_bytes()) != spec["sha256"]:
                raise ValueError(f"Source changed: {source}")
        yield term, data


def frozen_engine(plain, plan):
    # The local #806 bundle also contains a class overlay and a different TS
    # frontend. Use the identical classpath order and parser of both paper panels.
    engine = plain.parents[1] / "selectors/engine"
    pins = read(plain.parent / "matched-clients/pins.json")
    other = read(plain / "eight/pins.json")
    jars = pins["libraries"]
    if jars != {**other["libraries"], "usvm-ts-pbt.jar": plan["hintSha256"]}:
        raise ValueError("Panel JARs differ")
    names = (engine / "classpath").read_text().splitlines()
    if set(names) != jars.keys() or len(names) != len(jars) or pins["frontend"] != other["frontend"]:
        raise ValueError("Unexpected panel classpath or frontend")
    for name, expected in pins["frontend"].items():
        if sha((engine / "frontend/dist" / name).read_bytes()) != expected:
            raise ValueError(f"Changed frontend: {name}")

    paths = []
    for name in names:
        candidates = (plain / "engine" / name, plain / "eight/libraries" / name, engine / "lib" / name)
        path = next(p for p in candidates if p.is_file() and sha(p.read_bytes()) == jars[name])
        paths.append(str(path))
    plan.update(classpath=names, librariesSha256=digest(jars), frontendSha256=digest(pins["frontend"]))
    return engine, os.pathsep.join(paths)


def run(root, arm, java, data, folder, engine, cp):
    folder.mkdir(parents=True)
    request = folder / "request.json"
    request.write_bytes(data)
    artifact = folder / "campaign.json"
    node = Path(json.loads(data)["nodeExecutable"])
    runtime = root / "runtime"
    command = [str(java), "-Xmx1350m", f"-Dorg.usvm.ts.pbt.fastcheck.runtime={runtime / 'arithmetic'}",
               f"-Djava.io.tmpdir={folder}", "-cp", cp, "org.usvm.ts.pbt.cli.FastCheckCliKt",
               "campaign-file", str(request), str(artifact)]
    env = dict(os.environ, TMPDIR=str(folder), ETS_IR_PROVIDER="ts-frontend", ETS_FRONTEND_DIR=str(engine / "frontend"),
               PATH=str(node.parent) + os.pathsep + os.environ["PATH"])
    env.pop("ARKANALYZER_DIR", None)
    env.pop(FLAG, None)
    if arm == "candidate":
        env[FLAG] = "1"

    record = dict(arm=arm, requestSha256=sha(data), batch=env.get(FLAG), exit=None, watchdog=False,
                  started=datetime.now(timezone.utc).isoformat())
    print(folder.parent.name, arm, record["started"], flush=True)
    start = time.monotonic()
    with (folder / "stderr").open("xb") as log:
        try:
            proc = subprocess.Popen(command, cwd=engine, env=env, stderr=log, stdout=subprocess.DEVNULL,
                                    start_new_session=True)
            try:
                proc.wait(timeout=40)
            except subprocess.TimeoutExpired:
                record["watchdog"] = True
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                proc.wait()
            record["exit"] = proc.returncode
        except OSError as exc:
            record["error"] = str(exc)
    record.update(wallMs=round((time.monotonic()-start)*1000), finished=datetime.now(timezone.utc).isoformat())
    if artifact.exists():
        record["campaignSha256"] = sha(artifact.read_bytes())
    save(folder / "process.json", record)


def inspect_artifact(req, artifact, record):
    res = artifact["result"]
    concrete = res.get("concrete") or {}
    coverage = concrete.get("coverage") or {}
    export = concrete.get("inputExport") or {}
    records = export.get("records", [])
    files = coverage.get("files", [])
    symbolic = res.get("symbolic") or {}
    guide = symbolic.get("edgeGuidance") or {}
    selectors = [s for s in guide.get("diagnostics", []) if s.startswith("Coverage selector:")]
    hint = selectors == [f"Coverage selector: HINT (requested HINT, evidence {guide.get('evidenceStatus')})"]
    row = dict(record, stop=res.get("stop"), symbolic=symbolic.get("status"), selectors=selectors,
               activeHint=hint, evidence=guide.get("evidenceStatus"), diagnostic=res.get("diagnostic"),
               pbtStatus=concrete.get("status"), pbtFailure=(concrete.get("failure") or {}).get("kind"),
               numRuns=concrete.get("numRuns"), admitted=coverage.get("admittedInvocations"),
               exported=len(records), elapsedMillis=res.get("elapsedMillis"),
               executionTimeMillis=concrete.get("executionTimeMillis"), pbtReceivedAtMillis=res.get("pbtReceivedAtMillis"),
               captureTimeMillis=export.get("captureTimeMillis"))
    if row["stop"] == "EXECUTION_FAILURE" or row["exit"] not in (0, 1, 2):
        row["error"] = row["diagnostic"] or "execution failure"
    row["timeouts"] = [name for name, timed in (("campaign", row["stop"] == "DEADLINE"),
                                               ("symbolic", row["symbolic"] == "TIMEOUT"),
                                               ("concrete", row["pbtFailure"] == "timeout")) if timed]

    cfg = req["configuration"]
    sources = cfg["inputExportRequest"]["sources"]
    src = req["sourceRoot"]
    expected = {str(Path(src) / pin["module"]): pin["sha256"] for pin in sources}
    provenance = coverage.get("provenance", {})
    identity = coverage.get("identity", {})
    request_matches = (res.get("mode") == req["mode"] and res.get("propertyId") == req["property"]["id"]
                       and artifact.get("metadata", {}).get("sourceRoot") == src
                       and concrete.get("seed") == cfg["seed"] and export.get("verifiedSources") == sources
                       and identity.get("sourceSha256") == expected and provenance.get("request", {}).get("admittedOnly")
                       and artifact.get("configuration", {}).get("numRuns") == N)
    clean = all(export.get(key) == 0 for key in ("droppedInvocations", "pendingInvocations", "unsupportedInputs"))
    valid_inputs = all(r["phase"] == "generation" and r["admission"] == "admitted" and r["outcome"] == "holds"
                       and r["input"]["status"] == "captured" and r["input"]["value"]["kind"] == "array"
                       and len(r["input"]["value"]["elements"]) == len(req["property"]["inputs"]) for r in records)
    paths = {file["path"] for file in files}
    source_files = expected.keys() - {str(Path(src) / req["property"]["predicate"]["module"])}
    received = row["pbtReceivedAtMillis"]
    row["completePrefix"] = bool(request_matches and clean and valid_inputs and row["pbtStatus"] == "success"
                                 and row["numRuns"] == row["admitted"] == len(records) == N
                                 and concrete.get("numSkips") == concrete.get("numShrinks") == 0
                                 and received is not None and 0 <= received <= cfg["timeoutMillis"]
                                 and paths and len(paths) == len(files) and paths <= source_files)

    # Hash the complete ordered records, including the binary64 number encodings.
    exact = {f["path"]: [dict(location=b["location"], arms=b["arms"]) for b in f["branches"]
                         if b["type"] == "if"] for f in files}
    evidence = dict(inputs=records, identity=identity, provenance=provenance, exactIf=exact,
                    statements={f["path"]: f["statements"] for f in files},
                    branches={f["path"]: f["branches"] for f in files},
                    functions={f["path"]: f["functions"] for f in files},
                    initialGuidance={k: guide.get(k) for k in ("evidenceStatus", "initialCovered", "initialGoals",
                                                               "initialStatementGoals")})
    row["sha256"] = {key: digest(value) for key, value in evidence.items()}
    row["statements"] = sum(len(f["statements"]) for f in files)
    row["branches"] = sum(len(f["branches"]) for f in files)
    row["ifArms"] = sum(len(b["arms"]) for f in files for b in f["branches"] if b["type"] == "if")
    return row


def inspect(folder, arm, data):
    proc = read(folder / "process.json")
    if (proc["requestSha256"] != sha(data) or (folder / "request.json").read_bytes() != data
            or proc["arm"] != arm or proc["batch"] != ("1" if arm == "candidate" else None)):
        raise ValueError(f"Changed request or arm: {folder}")
    if proc["watchdog"]:
        return dict(proc, timeouts=["watchdog"])
    try:
        raw = (folder / "campaign.json").read_bytes()
        if sha(raw) != proc["campaignSha256"]:
            raise ValueError("Changed artifact")
        return inspect_artifact(json.loads(data), json.loads(raw), proc)
    except (OSError, KeyError, ValueError, TypeError) as exc:
        return dict(proc, error=proc.get("error") or str(exc))


def compare(term, order, rows):
    old, new = [rows[arm] for arm in ARMS]
    both = all(row.get("completePrefix") for row in rows.values())
    checks = {k: value == new.get("sha256", {}).get(k) for k, value in old.get("sha256", {}).items()} if both else {}
    active = both and all(r.get("activeHint") and not r.get("error") for r in rows.values())
    passed = bool(checks) and all(checks.values()) and active
    feedback = ("inputs", "identity", "provenance", "statements", "exactIf", "initialGuidance")
    same_feedback = active and all(checks.get(key) for key in feedback)
    gaps = {arm: round((datetime.fromisoformat(row["finished"]) - datetime.fromisoformat(row["started"]))
                       .total_seconds() * 1000) - row["wallMs"] for arm, row in rows.items()}
    # Symbolic results and timings are observations, not equality requirements.
    times = {}
    for name in ("executionTimeMillis", "pbtReceivedAtMillis", "elapsedMillis", "wallMs"):
        if both and old.get(name) is not None and new.get(name) is not None:
            times[name] = new[name] - old[name]
    return dict(term=term, order=order, verified=passed, same=checks, sameFeedback=same_feedback,
                clockGapMs=gaps, candidateMinusOriginalMs=times, runs=rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("original", "candidate", "plain", "out"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--panel", choices=["eight", "ten"], default="ten")
    parser.add_argument("--terms", nargs="+", default=CLIENTS)
    parser.add_argument("--seed", type=int, default=-1435519424)
    parser.add_argument("--stage", choices=["check", "run", "analyze"], default="run")
    args = parser.parse_args()
    roots = {arm: getattr(args, arm).resolve() for arm in ARMS}
    java = Path(os.environ["JAVA_HOME"]) / "bin/java"
    plan = prepare(roots, java)
    engine, cp = frozen_engine(args.plain.resolve(), plan)
    jobs = list(requests(args.plain.resolve(), args.panel, args.terms, args.seed))
    if len(set(args.terms)) != len(jobs):
        raise ValueError("Duplicate client")
    plan.update(seed=args.seed, panel=args.panel, terms=list(args.terms), requestSha256={t: sha(d) for t, d in jobs})
    if args.stage == "check":
        print(json.dumps(plan, indent=2))
        return
    out = args.out.resolve()
    if args.stage == "run":
        out.mkdir(parents=True)
        save(out / "plan.json", plan)
    elif read(out / "plan.json") != plan:
        raise ValueError("Changed plan")

    results = []
    for index, (term, data) in enumerate(jobs):
        order = ARMS if index % 2 == 0 else ARMS[::-1]
        rows = {}
        for arm in order:
            folder = out / term / arm
            if args.stage == "run":
                run(roots[arm], arm, java, data, folder, engine, cp)
            rows[arm] = inspect(folder, arm, data)
        result = compare(term, order, rows)
        results.append(result)
        print(term, result["verified"], result["same"], result["candidateMinusOriginalMs"], flush=True)
    report = dict(plan=plan, pairs=results, verified=sum(r["verified"] for r in results))
    if args.stage == "run":
        save(out / "summary.json", report)
    elif read(out / "summary.json") != json.loads(json.dumps(report)):
        raise ValueError("Changed summary")
    if report["verified"] != len(jobs):
        raise SystemExit(2)


if __name__ == "__main__":
    main()
