"""Post-campaign #785 replay. One native receipt per attempt, including timely goal crossings."""
from contextlib import contextmanager
import json
from pathlib import Path
import re
import struct
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "real"))
try:
    from evidence import tools
    from frozen import archive, original, save, schedule, sha
finally:
    sys.path.pop(0)


MODES = dict(U="SYMBOLIC_ONLY", S="SEQUENTIAL", F="COVERAGE_FEEDBACK", G="COVERAGE_FEEDBACK")
FEEDBACK = ("statementCoverageFeedback", "prioritizeNativeReplay", "skipKnownPbtInputs", "maxApproachReroutesPerGoal")
SELECTOR = re.compile(r"Coverage selector: (\w+) \(requested (\w+), evidence (\w+)\)")
INVALID = (AssertionError, OSError, KeyError, ValueError, IndexError, TypeError, AttributeError,
           struct.error, subprocess.SubprocessError)


def read(path):
    return json.loads(path.read_bytes())


@contextmanager
def replay_tools(z, out, deps, node):
    # The two archived studies share top-level module names, including the clients package.
    names = ("clients", "inputs", "oracles", "paths", "campaign_checks")
    previous = {name: sys.modules.pop(name) for name in names if name in sys.modules}
    try:
        with tools(z, out, deps, node) as models:
            yield models
    finally:
        sys.modules.update(previous)


def templates(z, work):
    raw = (work / "jobs.jsonl").read_bytes()
    assert sha(raw) == read(work / "pins.json")["jobs"]
    jobs = {j["label"]: j for j in map(json.loads, raw.splitlines()) if j["arm"] == "G"}
    result = {}
    for case in schedule(z):
        if case["panel"] != "main" or case["arm"] != "G":
            continue
        data = (work / case["label"] / "request.json").read_bytes()
        assert sha(data) == jobs[case["label"]]["sha256"]
        req, expected = json.loads(data), original(z, case)
        assert expected["configuration"].pop("inputSampling") == "source-neighbors"
        expected["sourceRoot"] = str(work / expected["sourceRoot"])
        expected["nodeExecutable"] = req["nodeExecutable"]
        assert req == expected
        result[case["term"], case["seed"]] = req
    assert len(result) == 24
    return result


def variant(guided, arm):
    req = dict(guided, mode=MODES[arm])
    if arm != "G":
        for name in FEEDBACK[1:]:
            req.pop(name)
    if arm in ("U", "S"):
        req.pop("statementCoverageFeedback")
    if arm == "U":
        req.pop("pbtAllocationMillis")
    return req


def load(folder, row, expected):
    proc = read(folder / "process.json")
    keys = ("exit", "wallMs", "watchdog", "flags", "samples", "loadUnavailable", "campaignSha256")
    row.update({key: proc.get(key) for key in keys})
    for field in ("panel", "term", "seed", "arm", "label", "mode", "block", "position", "requestSha256"):
        if field in row and field in proc:
            assert proc[field] == row[field], f"Process mismatch for {field}"
    assert proc.get("batch", "1") == "1", "Unexpected coverage adapter"
    row["requestSha256"] = proc["requestSha256"]
    data = (folder / "request.json").read_bytes()
    assert row["requestSha256"] == sha(data) and json.loads(data) == expected, "Request mismatch"
    for pin in expected["configuration"]["inputExportRequest"]["sources"]:
        assert sha((Path(expected["sourceRoot"]) / pin["module"]).read_bytes()) == pin["sha256"]
    if proc["watchdog"] or proc["exit"] not in (0, 1, 2):
        raise ValueError(f"Abnormal exit {proc['exit']}, watchdog={proc['watchdog']}")
    raw = (folder / "campaign.json").read_bytes()
    assert row["campaignSha256"] == sha(raw), "Campaign changed after exit"
    return json.loads(raw)


def groups_for(row, req, artifact, inputs):
    inputs.verify_campaign_identity(req, artifact)
    for name in FEEDBACK:
        assert req.get(name, False) == artifact.get(name, False), name
    result = artifact["result"]
    concrete, symbolic = result.get("concrete") or {}, result.get("symbolic") or {}
    if row["arm"] == "U":
        assert not concrete, "Unexpected PBT phase"
    solver = symbolic.get("solverStatistics") or {}
    if solver:
        assert solver["backend"] == "YICES" and solver["timeoutMillis"] == 250 and solver["useSoftConstraints"]

    guide = symbolic.get("edgeGuidance") or {}
    labels = [s for s in guide.get("diagnostics", []) if s.startswith("Coverage selector:")]
    match = SELECTOR.fullmatch(labels[0]) if len(labels) == 1 else None
    active, requested, evidence = match.groups() if match else (None, None, None)
    hinted = active == requested == "HINT" and evidence == guide.get("evidenceStatus")
    skipped = sum(r.get("deferredReplay") == "SKIPPED_PBT_DUPLICATE" for r in result.get("nativeReplayQueue", []))
    row.update(status=symbolic.get("status"), stop=result["stop"], elapsedMs=result["elapsedMillis"],
               active=active, hint=hinted, selector=labels, diagnostic=result.get("diagnostic"),
               unresolved=solver.get("unresolvedHardQueries"), skipped=skipped, pbtMs=result.get("pbtReceivedAtMillis"),
               pbtFailure=(concrete.get("failure") or {}).get("kind"))

    for event in result.get("symbolicGoalReplays", []):
        candidate = event["candidate"]
        assert candidate["propertyId"] == req["property"]["id"]
        assert candidate["sources"] == req["configuration"]["inputExportRequest"]["sources"]
    streams, omissions, late = inputs.admitted(artifact, req["configuration"]["timeoutMillis"])
    pbt = streams["pbt"]
    row.update(omissions=omissions, late=late, counts={k: len(v) for k, v in streams.items()})
    assert len(pbt) <= 160
    if len(pbt) == 160:
        row["prefix"] = inputs.digest([e["xs"] for e in pbt])

    # Only the PBT batch has a shared receipt time. Isolate every other replay in a fresh module.
    groups = [dict(name="pbt", inputs=pbt)] if pbt else []
    extra = sorted(streams["symbolic"] + streams["crossing"], key=lambda e: e["at"])
    groups.extend(dict(name=f"symbolic-{i}", inputs=[e]) for i, e in enumerate(extra))
    if not groups:
        raise ValueError("No timely admitted input")
    return groups


def record(row, sites, groups, receipt, inputs, paths):
    term = row["term"]
    inputs.confirm(term, groups, receipt)
    assert receipt["conditions"] == sites and receipt["positive"]["hit"] and not receipt["mutations"]
    initial, symbolic, first, symbolic_first = set(), set(), {}, {}
    prefix_hits, symbolic_hits = [], []
    for group, native in zip(groups, receipt["groups"]):
        assert not native["rejected"], "Native outcome mismatch"
        entries = group["inputs"]
        failures = [dict(index=i, xs=e["xs"], outcome=e["outcome"]) for i, e in enumerate(entries)
                    if e["outcome"] in ("FALSE", "THREW")]
        assert native["failures"] == failures
        if failures:
            row["confirmedViolation"] = True
        edges = paths.branches(term, [e["xs"] for e in entries], sites)
        assert native["branches"] == sorted(edges), "Path model disagrees with native replay"
        is_pbt = group["name"] == "pbt"
        covered, hits = (initial, prefix_hits) if is_pbt else (symbolic, symbolic_hits)
        covered.update(edges)
        stamp = entries[0]["at"]
        assert all(e["at"] == stamp and 0 <= stamp <= 18000 for e in entries)
        for edge in edges:
            first[edge] = min(stamp, first.get(edge, stamp))
            if not is_pbt:
                symbolic_first[edge] = min(stamp, symbolic_first.get(edge, stamp))
        if native["hits"]:
            hits.append(stamp)

    if row["confirmedViolation"]:
        raise ValueError("Native property violation outside the #785 all-HOLDS sample")
    clean = dict(row["omissions"])
    clean["symbolicUncheckedInputs"] = max(0, clean["symbolicUncheckedInputs"] - row["skipped"])
    policy_ok = row["arm"] in ("U", "S") or row["hint"]
    complete = row["arm"] == "U" or row["prefix"] is not None
    strict = (policy_ok and complete and row["exit"] == 0 and not row["watchdog"] and row["stop"] == "COMPLETED"
              and row["status"] == "NO_VIOLATION_REACHED" and row["unresolved"] == 0 and row["elapsedMs"] <= 18000
              and row["pbtFailure"] in (None, "timeout") and not row["late"] and not any(clean.values()))
    row.update(checked=True, strict=strict, branches=sorted(first), firstTimes=first, hit=bool(prefix_hits or symbolic_hits),
               targetMs=min(prefix_hits + symbolic_hits, default=None), prefixBranches=sorted(initial),
               prefixTarget=bool(prefix_hits), symbolicBranches=sorted(symbolic), symbolicTarget=bool(symbolic_hits),
               symbolicTargetMs=min(symbolic_hits, default=None), symbolicFirstTimes=symbolic_first)


def audit(plain, base, jobs, out):
    """Return one record per #785 attempt. Missing or unusable evidence remains explicitly unchecked."""
    if not jobs:
        return []
    root, out = plain.resolve().parents[1], out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    rows = []
    with archive(root / "directions/real/usvm-real-classes-v2.zip") as z:
        originals = templates(z, plain.resolve() / "eight")
        node, = {r["nodeExecutable"] for r in originals.values()}
        with replay_tools(z, out, root / "selector-audit", node) as (inputs, paths):
            for job in jobs:
                row = dict(job, checked=False, strict=False, error=None, branches=[], firstTimes={}, hit=False,
                           targetMs=None, prefix=None, prefixBranches=[], prefixTarget=False, symbolicBranches=[],
                           symbolicTarget=False, symbolicTargetMs=None, symbolicFirstTimes={}, denominator=None,
                           confirmedViolation=False,
                           counts={}, late=None, omissions={}, status=None, active=None, hint=False)
                rows.append(row)
                try:
                    term, label = job["term"], Path(job["label"])
                    assert job["panel"] == "eight" and not label.is_absolute() and ".." not in label.parts
                    sites = json.loads(z.read(f"control/main/{term}.json"))["receipt"]["conditions"]
                    row["denominator"] = 2 * len(sites)
                    req = variant(originals[term, job["seed"]], job["arm"])
                    artifact = load(base / label, row, req)
                    groups = groups_for(row, req, artifact, inputs)
                    _, _, spec = inputs.client("main", term)
                    spec["mutate"] = False
                    receipt = inputs.native(spec, groups, inputs.root)
                    save(out / label / "receipt.json", receipt)
                    record(row, sites, groups, receipt, inputs, paths)
                except INVALID as exc:
                    row["error"] = f"{type(exc).__name__}: {exc}"
    return rows
