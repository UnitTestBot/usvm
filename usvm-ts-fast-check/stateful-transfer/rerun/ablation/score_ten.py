"""Audit #714 in a separate Node process, retaining only the original campaign clocks."""
from collections import defaultdict, deque
import json
from pathlib import Path
import re
import struct
import subprocess
from tempfile import TemporaryDirectory
from types import ModuleType

from clients import study


MODES = dict(U="SYMBOLIC_ONLY", S="SEQUENTIAL", G="COVERAGE_FEEDBACK")
PREFIX = 160
SELECTOR = re.compile(r"Coverage selector: (\w+) \(requested (\w+), evidence (\w+)\)")


def read(path):
    return json.loads(path.read_bytes())


def digest(xs):
    return study.sha(b"".join(struct.pack(">d", value) for values in xs for value in values))


def references(z, plain):
    """Bind each property to the #714 archive and the saved independent integer stream."""
    saved = plain / "direct_ten"
    plan = read(saved / "plan.json")
    cases = {c["id"]: c for c in study.read(z, "paired/source/manifest.json")}
    targets = {c["id"]: c["location"] for c in study.read(z, "paired/source/native.json")["results"]}
    refs = {}
    for job, request in study.paired_schedule(z):
        if job["wave"] != "source" or job["arm"] != "G":
            continue
        term, seed = job["term"], job["seed"]
        case = cases[term]
        # paired_schedule compares the original source and arithmetic requests after yielding.
        request = dict(request, configuration=request["configuration"].copy())
        config = request["configuration"]
        sampling = config.pop("inputSampling")
        assert sampling == "source-neighbors" and config["numRuns"] == PREFIX
        request.update(sourceRoot=str(plain.parent / "matched-clients" / request["sourceRoot"]),
                       nodeExecutable=plan["node"])
        assert request == read(plain / "ten" / job["label"] / "request.json")
        assert case["sourceSha256"] == {s["module"]: s["sha256"] for s in config["inputExportRequest"]["sources"]}

        control, = [r for r in plan["jobs"] if r["term"] == term and r["seed"] == seed and r["arm"] == "P"]
        folder = saved / control["label"]
        proc = read(folder / "process.json")
        raw = (folder / "result.json").read_bytes()
        assert proc["request"] == control["sha256"] and proc["result"] == study.sha(raw) and proc["exit"] == 0
        direct = json.loads(raw)
        assert direct["seed"] == seed and len(direct["prefix"]) == PREFIX
        assert direct["digest"] == digest(direct["prefix"])
        receipt = read(folder / "receipt.json")
        assert receipt["conditions"] == direct["conditions"] and receipt["target"] == targets[term]
        prefix, = [g for g in receipt["groups"] if g["name"] == "prefix"]
        assert prefix["n"] == PREFIX and not prefix["rejected"] and not prefix["failures"]
        spec = dict(root=request["sourceRoot"], pins=case["sourceSha256"], target=targets[term],
                    method=request["property"]["predicate"], domains=[p["domain"] for p in request["property"]["inputs"]],
                    witness=case["witness"], negative=case["nonWitness"], mutate=False)
        refs[term, seed] = dict(request=request, spec=spec, conditions=direct["conditions"],
                                prefix=direct["prefix"], prefixReceipt=prefix)
    assert len(refs) == 30
    return refs


def load_attempt(base, job, reference, checks, row):
    label = Path(job["label"])
    assert not label.is_absolute() and ".." not in label.parts
    folder = base / label
    proc = read(folder / "process.json")
    assert all(proc.get(k, v) == v for k, v in job.items()), "Process belongs to a different trial"
    assert proc.get("batch", "1") == "1", "Unexpected coverage adapter"
    row.update({k: proc.get(k) for k in ("flags", "samples", "loadUnavailable")})
    row.update(exit=proc["exit"], wallMs=proc["wallMs"], watchdog=proc["watchdog"])
    if proc["watchdog"] or proc["exit"] not in (0, 1, 2):
        raise ValueError("Watchdog timeout" if proc["watchdog"] else f"Process exit {proc['exit']}")

    arm = job["arm"]
    expected = dict(reference["request"], mode=MODES[arm])
    if arm != "G":
        del expected["statementCoverageFeedback"]
    if arm == "U":
        del expected["pbtAllocationMillis"]
    data = (folder / "request.json").read_bytes()
    assert proc["requestSha256"] == study.sha(data) and json.loads(data) == expected, "Unexpected request"
    for module, pin in reference["spec"]["pins"].items():
        assert study.sha((Path(expected["sourceRoot"]) / module).read_bytes()) == pin, "Source mismatch"
    raw = (folder / "campaign.json").read_bytes()
    assert proc["campaignSha256"] == study.sha(raw), "Campaign checksum mismatch"
    artifact = json.loads(raw)
    checks.verify_campaign_identity(expected, artifact)
    assert bool(artifact.get("statementCoverageFeedback")) == (arm == "G")
    result = artifact["result"]
    symbolic = result.get("symbolic") or {}
    solver = symbolic.get("solverStatistics") or {}
    if solver:
        assert solver["backend"] == "YICES" and solver["timeoutMillis"] == 1000 and solver["useSoftConstraints"]
    guide = symbolic.get("edgeGuidance") or {}
    selectors = [s for s in guide.get("diagnostics", []) if s.startswith("Coverage selector:")]
    match = SELECTOR.fullmatch(selectors[0]) if len(selectors) == 1 else None
    active, requested, evidence = match.groups() if match else (None, None, None)
    hinted = active == requested == "HINT" and evidence == guide.get("evidenceStatus")
    assert arm == "G" or not guide, "Unexpected coverage feedback"
    assert arm != "U" or result.get("concrete") is None, "Unexpected PBT"
    row.update(campaignSha256=proc["campaignSha256"], requestSha256=proc["requestSha256"],
               stop=result["stop"], status=symbolic.get("status"), diagnostic=result.get("diagnostic"),
               elapsedMs=result["elapsedMillis"], pbtMs=result.get("pbtReceivedAtMillis"), hint=hinted,
               active=active, selector=selectors, unresolved=solver.get("unresolvedHardQueries"),
               pbtFailure=((result.get("concrete") or {}).get("failure") or {}).get("kind"),
               confirmation=(result.get("confirmation") or {}).get("status"))
    return artifact


def groups_for(checks, artifact, row):
    """A PBT batch has one receipt time. Isolate each completed symbolic replay by input."""
    result = artifact["result"]
    deadline = artifact["configuration"]["timeoutMillis"]
    batches, row["omissions"] = checks.replay_inputs(artifact)
    stamps = defaultdict(deque)
    for event in result.get("symbolicInputReplays", []):
        candidate, native = event["candidate"], event["replay"]
        if not event["completedWithinDeadline"]:
            row["late"] += 1
        elif (event.get("predictedOutcomes") == ["HOLDS"] and native["outcome"] == "HOLDS"
              and checks.native_coverage_matches(candidate, native)):
            stamps[checks.input_key(candidate["inputs"])].append(event.get("nativeValidationFinishedAtMillis"))
    # #714 excludes partial-path goal checks, even if a later path visits the same site.
    row["excludedCrossing"] = len(result.get("symbolicGoalReplays", []))
    groups = {}
    for batch in batches:
        phase = batch["id"]
        assert phase in ("pbt", "symbolic")
        for index, item in enumerate(batch["inputs"]):
            assert item["admission"] == "ADMITTED"
            if phase == "pbt":
                at = row["pbtMs"]
            elif item["outcome"] == "HOLDS":
                at = stamps[checks.input_key(item["inputs"])].popleft()
            else:
                at = result.get("confirmationFinishedAtMillis")
            if at is None or not 0 <= at <= deadline:
                row["late"] += 1
                continue

            values = item["inputs"]
            assert all(v["kind"] == "number" and v["value"] == "finite" for v in values)
            xs = [struct.unpack(">d", bytes.fromhex(v["bits"]))[0] for v in values]
            name = "pbt" if phase == "pbt" else f"symbolic-{index}"
            group = groups.setdefault(name, dict(name=name, phase=phase, at=at, inputs=[]))
            group["inputs"].append(dict(xs=xs, outcome=item["outcome"]))
            row["counts"][phase] += 1
    return list(groups.values())


def replay(out, script, engine, reference, row, groups):
    """A saved receipt may be reused only for the same campaign, script and ordered inputs."""
    path = out / "ten" / row["term"] / str(row["seed"]) / (row["arm"] + ".json")
    path.parent.mkdir(parents=True, exist_ok=True)
    stamp = path.with_suffix(".sha256.json")
    spec = dict(reference["spec"], groups=groups)
    data = json.dumps(spec, sort_keys=True, allow_nan=False).encode()
    pins = dict(campaign=row["campaignSha256"], request=row["requestSha256"],
                script=study.sha(script.read_bytes()), spec=study.sha(data))
    if path.exists() or stamp.exists():
        assert read(stamp) == dict(pins, receipt=study.sha(path.read_bytes())), "Stale replay receipt"
    else:
        source = script.with_name("spec.json")
        source.write_bytes(data)
        command = [reference["request"]["nodeExecutable"], script, engine / "arithmetic", source, path]
        subprocess.run(command, check=True, timeout=120)
        study.save(stamp, dict(pins, receipt=study.sha(path.read_bytes())))
    row["receiptSha256"] = study.sha(path.read_bytes())
    return read(path)


def score(row, reference, artifact, groups, receipt):
    target = reference["spec"]["target"]
    assert receipt["target"] == target and receipt["text"] == target["text"]
    assert receipt["node"] == "v22.23.1" and receipt["typescript"] == "5.9.2"
    assert receipt["positive"]["hit"] and not receipt["mutations"]
    assert receipt["conditions"] == reference["conditions"]
    assert len(groups) == len(receipt["groups"])
    universe = {f"{c['at']}-{i}" for c in receipt["conditions"] for i in (0, 1)}
    assert len(universe) == row["denominator"]

    first, symbolic_first = {}, {}
    times = {"pbt": [], "symbolic": []}
    branches = {"pbt": set(), "symbolic": set()}
    failures = []
    prefix = None
    for group, item in zip(groups, receipt["groups"]):
        assert item["name"] == group["name"] and item["n"] == len(group["inputs"])
        assert not item["rejected"] and set(item["branches"]) <= universe
        expected = [dict(index=i, **v) for i, v in enumerate(group["inputs"]) if v["outcome"] != "HOLDS"]
        assert item["failures"] == expected
        failures.extend(dict(f, group=group["name"], at=group["at"]) for f in expected)
        phase, at = group["phase"], group["at"]
        if phase == "pbt":
            xs = [v["xs"] for v in group["inputs"]]
            assert len(xs) <= PREFIX
            if len(xs) == PREFIX:
                prefix = digest(xs)
                assert prefix == digest(reference["prefix"]), "Different fast-check stream"
                assert all(item[k] == reference["prefixReceipt"][k] for k in ("branches", "hits"))
        if item["hits"]:
            assert all(1 <= i <= item["n"] for i in item["hits"])
            times[phase].append(at)
        branches[phase].update(item["branches"])
        for edge in item["branches"]:
            first[edge] = min(at, first.get(edge, at))
            if phase == "symbolic":
                symbolic_first[edge] = min(at, symbolic_first.get(edge, at))

    if failures:
        row.update(confirmedViolation=True, failures=failures, error="Confirmed violation outside #714 HOLDS sample")
        return
    concrete = artifact["result"].get("concrete") or {}
    complete = row["arm"] == "U" or (prefix and concrete["status"] == "success" and concrete["numRuns"] == PREFIX
                                    and concrete["numSkips"] == concrete["numShrinks"] == 0)
    strict = (complete and row["exit"] == 0 and row["stop"] == "COMPLETED" and row["elapsedMs"] <= 18000
              and not row["late"] and not any(row["omissions"].values()) and row["unresolved"] == 0
              and row["status"] == "NO_VIOLATION_REACHED" and (row["arm"] != "G" or row["hint"]))
    target_ms = min(times["pbt"] + times["symbolic"], default=None)
    row.update(checked=True, strict=bool(strict), branches=sorted(first), firstTimes=first,
               hit=target_ms is not None, targetMs=target_ms, prefix=prefix,
               prefixBranches=sorted(branches["pbt"]), prefixTarget=bool(times["pbt"]),
               symbolicBranches=sorted(branches["symbolic"]), symbolicTarget=bool(times["symbolic"]),
               symbolicTargetMs=min(times["symbolic"], default=None), symbolicFirstTimes=symbolic_first)


def audit(plain, base, jobs, out):
    """One row per trial, including missing, late, partial and unconfirmed results."""
    if not jobs:
        return []
    plain = Path(plain).resolve()
    out = Path(out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    root = plain.parents[1]
    rows = []
    with study.opened(root / "directions/real/usvm-pbt-study.zip") as z, TemporaryDirectory(dir=out) as tmp:
        refs = references(z, plain)
        checks = ModuleType("campaign_checks")
        exec(z.read(study.BASE + "campaign_checks.py"), vars(checks))
        script = Path(tmp) / "replay.cjs"
        script.write_bytes(z.read(study.BASE + "replay.cjs"))
        for job in jobs:
            assert job["panel"] == "ten" and job["arm"] in MODES
            ref = refs[job["term"], job["seed"]]
            row = dict(job, checked=False, error=None, strict=False, branches=[], firstTimes={}, hit=False,
                       targetMs=None, prefix=None, prefixBranches=[], prefixTarget=False, symbolicBranches=[],
                       symbolicTarget=False, symbolicTargetMs=None, symbolicFirstTimes={}, status=None,
                       active=None, hint=False, denominator=2 * len(ref["conditions"]),
                       confirmedViolation=False, counts=dict(pbt=0, symbolic=0), late=0, omissions={})
            rows.append(row)
            try:
                artifact = load_attempt(base, job, ref, checks, row)
                groups = groups_for(checks, artifact, row)
                if not groups:
                    row["error"] = "No timely admitted input"
                    continue
                receipt = replay(out, script, root / "selectors/engine", ref, row, groups)
                score(row, ref, artifact, groups, receipt)
            except (AssertionError, ValueError, KeyError, TypeError, IndexError, AttributeError,
                    OSError, struct.error, subprocess.SubprocessError) as exc:
                row["error"] = f"{type(exc).__name__}: {exc}"
    return rows
