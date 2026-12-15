"""Bind model results to clocked events and to the independent Node replay of each event."""
from collections import Counter
from datetime import datetime
import json
from pathlib import Path
import sys

from replay import eight, read, sha, ten
from collect import transform

ARMS = {"ten": "USG", "eight": "USFG"}
BUDGET = 18000


def key(row):
    return row["panel"], row["term"], row["seed"]


def stamp(group):
    if "at" in group:
        return group["at"]
    return group["inputs"][0]["at"]


def models(root):
    sys.path.insert(0, str(root.resolve() / "observer"))
    names = ("clients", "inputs", "oracles", "paths", "campaign_checks")
    previous = {name: sys.modules.pop(name) for name in names if name in sys.modules}
    try:
        import campaign_checks
        import inputs
        import paths
        assert inputs.root == paths.root == (root / "observer").resolve()
        return campaign_checks, inputs, paths
    finally:
        sys.path.pop(0)
        for name in names:
            sys.modules.pop(name, None)
        sys.modules.update(previous)


def bind(groups, receipt, row):
    assert len(groups) == len(receipt["groups"]) and receipt["positive"]["hit"]
    assert receipt["node"] == "v22.23.1" and receipt["typescript"] == "5.9.2"
    assert not receipt["mutations"] and 2 * len(receipt["conditions"]) == row["denominator"]
    universe = {f"{c['at']}-{i}" for c in receipt["conditions"] for i in (0, 1)}
    assert len(universe) == row["denominator"]
    initial, symbolic, first = set(), {}, {}
    hits, rank, prefix_hit, symbolic_hits = [], 0, False, []
    first_goal_rank = None
    details = sorted(zip(groups, receipt["groups"]), key=lambda pair: stamp(pair[0]))
    for group, native in details:
        assert group["name"] == native["name"] and native["n"] == len(group["inputs"])
        assert not native["rejected"] and not native["failures"]
        assert all(e["outcome"] == "HOLDS" for e in group["inputs"])
        at = stamp(group)
        assert 0 <= at <= BUDGET and set(native["branches"]) <= universe
        is_prefix = group["name"] == "pbt"
        if is_prefix:
            assert at == row["pbtMs"]
            if native["n"] == 160:
                assert row["prefix"] == ten.digest([item["xs"] for item in group["inputs"]])
            initial.update(native["branches"])
            prefix_hit = bool(native["hits"])
        else:
            assert native["n"] == 1
            rank += 1
        for edge in native["branches"]:
            first.setdefault(edge, at)
            if not is_prefix:
                symbolic.setdefault(edge, at)
        if native["hits"]:
            index = native["hits"][0] - 1
            assert 0 <= index < native["n"]
            hits.append((at, group["inputs"][index]["xs"]))
            if not is_prefix:
                symbolic_hits.append(at)
                if first_goal_rank is None:
                    first_goal_rank = rank

    assert sorted(initial) == row["prefixBranches"] and prefix_hit == row["prefixTarget"]
    assert first == row["firstTimes"] and sorted(first) == row["branches"]
    assert symbolic == row["symbolicFirstTimes"] and sorted(symbolic) == row["symbolicBranches"]
    assert bool(hits) == row["hit"] and bool(symbolic_hits) == row["symbolicTarget"]
    assert row["targetMs"] == (hits[0][0] if hits else None)
    assert row["symbolicTargetMs"] == min(symbolic_hits, default=None)
    row.update(targetInput=hits[0][1] if hits else None, targetRank=first_goal_rank,
               targetLine=receipt["target"]["line"], targetModule=receipt["target"]["module"])


def checked_duplicates(artifact):
    """Each skipped queue entry must refer to an earlier admitted, identical PBT tuple."""
    result = artifact["result"]
    queue = [item for item in result.get("nativeReplayQueue", []) if item.get("deferredReplay") == "SKIPPED_PBT_DUPLICATE"]
    if not queue:
        return 0

    assert artifact.get("skipKnownPbtInputs") is True
    records = result["concrete"]["inputExport"]["records"]
    completed = result["symbolic"]["completedInputs"]
    seen = set()
    for item in queue:
        j = item["pbtInputIndex"]
        assert type(j) is int and 0 <= j < len(records)
        record = records[j]
        assert (record["phase"], record["admission"], record["outcome"]) == ("generation", "admitted", "holds")
        captured = record["input"]
        assert captured["status"] == "captured" and captured["value"]["kind"] == "array"
        indices = item["inputIndices"]
        assert isinstance(indices, list) and indices
        for i in indices:
            assert type(i) is int and 0 <= i < len(completed) and i not in seen
            assert completed[i]["expectedOutcome"] == "HOLDS"
            assert completed[i]["inputs"] == captured["value"]["elements"], "Skipped tuple differs from PBT"
            seen.add(i)
    return len(queue)


def work(row, artifact):
    result = artifact["result"]
    symbolic = result.get("symbolic") or {}
    stats = symbolic.get("solverStatistics") or {}
    guide = symbolic.get("edgeGuidance") or {}
    counts = guide.get("selectionCounts") or {}
    calls = result.get("symbolicInputReplays", [])
    goals = result.get("symbolicGoalReplays", [])
    skipped = checked_duplicates(artifact)
    assert row["status"] == symbolic.get("status") and row["elapsedMs"] == result["elapsedMillis"]
    assert row["pbtMs"] == result.get("pbtReceivedAtMillis") and row["stop"] == result["stop"]
    assert row["unresolved"] == stats.get("unresolvedHardQueries")
    assert row.get("skipped", skipped) == skipped
    assert row["arm"] in ("F", "G") or not guide
    row.update(confirmation=(result.get("confirmation") or {}).get("status"),
               checks=stats.get("checks"), unknown=stats.get("unknownChecks"),
               solveMs=stats.get("elapsedNanos", 0) / 1e6, symbolicBudget=stats.get("symbolicTimeoutMillis"),
               completed=len(symbolic.get("completedInputs", [])), replays=len(calls), crossings=len(goals),
               skipped=skipped,
               reroutes=counts.get("multiStateReroutes"), initialGoals=len(guide.get("initialGoals", [])),
               initialCovered=len(guide.get("initialCovered", [])),
               statementGoals=len(guide.get("initialStatementGoals", [])),
               replayStatus=dict(Counter(e["status"] for e in guide.get("replays", []))))


def ten_reference(base, req, control, groups, path, proc):
    """Reconstruct exactly the #714 native specification, without resolving the historical source root."""
    manifest = base / "observer/manifest.json"
    assert sha(manifest) == "aa23bd6f43ce17dd2b6e13b6f478e269215f0b0a29aea22d865a30c8e867a655"
    case, = [c for c in read(manifest) if c["id"] == control["term"]]
    assert case["sourceSha256"] == control["pins"]
    receipt = control["receipt"]
    spec = dict(root=req["sourceRoot"], pins=control["pins"], target=receipt["target"],
                method=req["property"]["predicate"], domains=control["domains"],
                witness=case["witness"], negative=case["nonWitness"], mutate=False)
    data = json.dumps(dict(spec, groups=groups), sort_keys=True, allow_nan=False).encode()
    expected = dict(campaign=proc["campaignSha256"], request=proc["requestSha256"],
                    script=sha(base / "observer/replay.cjs"), receipt=sha(path), spec=ten.study.sha(data))
    assert read(path.with_suffix(".sha256.json")) == expected, f"Native replay binding changed: {path}"
    prefix, = [g for g in receipt["groups"] if g["name"] == "prefix"]
    return dict(spec=spec, conditions=receipt["conditions"], prefix=control["result"]["prefix"], prefixReceipt=prefix)


def rescore(base, row, proc, req, artifact, control, tools):
    checks, inputs, paths = tools
    result = artifact["result"]
    symbolic = result.get("symbolic") or {}
    conditions = control["receipt"]["conditions"]
    verify = dict(arm=proc["arm"], term=proc["term"], exit=proc["exit"], watchdog=proc["watchdog"],
                  denominator=2 * len(conditions), prefix=None, confirmedViolation=False, error=None)
    assert not verify["watchdog"] and verify["exit"] in (0, 1, 2)
    if row["panel"] == "ten":
        guide = symbolic.get("edgeGuidance") or {}
        labels = [s for s in guide.get("diagnostics", []) if s.startswith("Coverage selector:")]
        match = ten.SELECTOR.fullmatch(labels[0]) if len(labels) == 1 else None
        active, requested, evidence = match.groups() if match else (None, None, None)
        solver = symbolic.get("solverStatistics") or {}
        if solver:
            assert solver["backend"] == "YICES" and solver["timeoutMillis"] == 1000 and solver["useSoftConstraints"]
        assert verify["arm"] != "U" or result.get("concrete") is None
        assert bool(artifact.get("statementCoverageFeedback")) == (verify["arm"] == "G")
        verify.update(confirmedViolation=False, active=active, selector=labels, status=symbolic.get("status"),
                      hint=active == requested == "HINT" and evidence == guide.get("evidenceStatus"),
                      pbtMs=result.get("pbtReceivedAtMillis"), elapsedMs=result["elapsedMillis"], stop=result["stop"],
                      pbtFailure=((result.get("concrete") or {}).get("failure") or {}).get("kind"),
                      confirmation=(result.get("confirmation") or {}).get("status"),
                      diagnostic=result.get("diagnostic"), unresolved=solver.get("unresolvedHardQueries"),
                      late=0, counts=dict(pbt=0, symbolic=0))
        groups = ten.groups_for(checks, artifact, verify)
        path = (base / "receipts" / proc["label"]).with_suffix(".json")
        ref = ten_reference(base, req, control, groups, path, proc)
    else:
        groups = eight.groups_for(verify, req, artifact, inputs)
        path = base / "receipts" / proc["label"] / "receipt.json"

    assert groups and sha(path) == row["receiptSha256"]
    native = read(path)
    for field in ("conditions", "target", "text", "positive"):
        assert native[field] == control["receipt"][field], (proc["label"], field)
    for group in groups:
        if group["name"] == "pbt":
            xs = [e["xs"] for e in group["inputs"]]
            assert ten.digest(xs) == ten.digest(control["result"]["prefix"][:len(xs)])
    if row["panel"] == "ten":
        ten.score(verify, ref, artifact, groups, native)
    else:
        eight.record(verify, conditions, groups, native, inputs, paths)
    mismatches = {k for k, v in verify.items() if k not in row or row[k] != v}
    assert not mismatches, (proc["label"], mismatches)
    bind(groups, native, row)


def check_run(base, row, tools):
    checks, inputs, paths = tools
    label = row["label"]
    folder = base / label
    assert label == "{panel}/{term}/{seed}/{arm}".format(**row)
    proc = read(folder / "process.json")
    assert proc["batch"] == "1"
    master = (folder.parent / "G/request.json").read_bytes()
    data = (folder / "request.json").read_bytes()
    assert data == transform(master, row["arm"])
    assert sha(folder / "request.json") == row["requestSha256"] == proc["requestSha256"]
    req = json.loads(data)
    cfg = req["configuration"]
    assert cfg["timeoutMillis"] == BUDGET and cfg["numRuns"] == 160 and cfg["seed"] == row["seed"]
    assert "inputSampling" not in cfg and "generator" not in req["property"] and req["completedInputLimit"] == 256
    control = read(base / "controls" / row["panel"] / row["term"] / f"{row['seed']}.json")
    assert key(control) == key(row)
    assert control["domains"] == [p["domain"] for p in req["property"]["inputs"]]
    pins = cfg["inputExportRequest"]["sources"]
    assert {p["module"]: p["sha256"] for p in pins} == control["pins"]
    for pin in pins:
        assert sha(base / "subjects" / row["panel"] / row["term"] / pin["module"]) == pin["sha256"]

    duration = datetime.fromisoformat(proc["finished"]) - datetime.fromisoformat(proc["started"])
    row["clockGapMs"] = round(duration.total_seconds() * 1000 - proc["wallMs"], 3)
    for name in ("wallMs", "exit", "watchdog", "flags", "loadUnavailable", "samples", "position"):
        assert row[name] == proc[name]
    if "campaignSha256" not in proc:
        assert not row["checked"] and not row["strict"] and row["error"] and not row["branches"]
        return
    assert sha(folder / "campaign.json") == proc["campaignSha256"] == row["campaignSha256"]
    artifact = read(folder / "campaign.json")
    checks.verify_campaign_identity(req, artifact)
    if row["checked"]:
        rescore(base, row, proc, req, artifact, control, tools)
    else:
        assert row["error"] and not row["strict"] and not row["branches"]
    work(row, artifact)


def load(base):
    from controls import rows
    plan = read(base / "plan.json")
    assert plan["batch"] and len(plan["jobs"]) == 186
    observed = {r["label"]: r for panel in ARMS for r in read(base / (panel + ".json"))}
    assert len(observed) == 186
    direct = rows(base / "controls")
    pairs = {key(r): {"P": r} for r in direct}
    assert len(pairs) == len(direct) == 54
    tools = models(base)
    last = None
    for job in plan["jobs"]:
        row = observed.pop(job["label"])
        proc = read(base / row["label"] / "process.json")
        assert all(row[k] == proc[k] == v for k, v in job.items())
        assert last is None or proc["started"] >= last
        last = proc["finished"]
        check_run(base, row, tools)
        case = pairs[key(row)]
        assert row["arm"] not in case and row["denominator"] == case["P"]["denominator"]
        if row["arm"] == "U":
            assert row["prefix"] is None and not row["prefixBranches"]
        elif row["checked"] and row["prefix"] is not None:
            assert all(row[k] == case["P"][k] for k in ("prefix", "prefixBranches", "prefixTarget"))
        case[row["arm"]] = row

    for (panel, term, seed), case in sorted(pairs.items()):
        assert set(case) == set("P" + ARMS[panel])
        yield case
