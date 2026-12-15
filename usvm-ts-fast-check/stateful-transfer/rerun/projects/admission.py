"""Clock and source checks for the four-way #806 experiment."""
from collections import Counter
import re
import struct

from launch import sha

BUDGET = 18_000
SELECTOR = re.compile(r"Coverage selector: (\w+) \(requested (\w+), evidence (\w+)\)")
SWITCHES = ("statementCoverageFeedback", "prioritizeNativeReplay", "skipKnownPbtInputs", "maxApproachReroutesPerGoal")


def digest(inputs):
    return sha(b"".join(struct.pack(">d", v) for xs in inputs for v in xs))


def decode(values, domains):
    assert len(values) == len(domains)
    xs = []
    for value, domain in zip(values, domains):
        assert value["kind"] == "number" and value["value"] == "finite"
        x, = struct.unpack(">d", bytes.fromhex(value["bits"]))
        assert x.is_integer() and domain["min"] <= x <= domain["max"]
        xs.append(x)
    return xs


def skipped_keys(checks, artifact, prefix):
    """Only waive a missing replay for an identical, timely PBT tuple."""
    result = artifact["result"]
    completed = (result.get("symbolic") or {}).get("completedInputs", [])
    keys, indices = set(), set()
    for job in result.get("nativeReplayQueue", []):
        if job.get("deferredReplay") != "SKIPPED_PBT_DUPLICATE":
            continue
        assert artifact["skipKnownPbtInputs"] and job["inputIndices"]
        records = result["concrete"]["inputExport"]["records"]
        j = job["pbtInputIndex"]
        assert type(j) is int and 0 <= j < len(records)
        record = records[j]
        assert (record["phase"], record["admission"], record["outcome"]) == ("generation", "admitted", "holds")
        assert record["input"]["status"] == "captured" and record["input"]["value"]["kind"] == "array"
        inputs = record["input"]["value"]["elements"]
        for i in job["inputIndices"]:
            assert type(i) is int and 0 <= i < len(completed) and i not in indices
            assert completed[i]["inputs"] == inputs and completed[i]["expectedOutcome"] == "HOLDS"
            indices.add(i)
        key = checks.input_key(inputs)
        if key in prefix:
            keys.add(key)
    checked = {checks.input_key(event["candidate"]["inputs"]) for event in result.get("symbolicInputReplays", [])}
    return keys - checked


def diagnostics(row, req, artifact):
    result = artifact["result"]
    symbolic, concrete = result.get("symbolic") or {}, result.get("concrete") or {}
    assert all(req.get(k, False) == artifact.get(k, False) for k in SWITCHES)
    assert row["arm"] != "U" or not concrete
    assert not concrete or concrete["runtimeVersion"] == "v22.23.1"
    stats = symbolic.get("solverStatistics") or {}
    if stats:
        assert stats["backend"] == "YICES" and stats["useSoftConstraints"]
        assert stats["timeoutMillis"] == req["solverTimeoutMillis"] in (250, 1000, 2000)

    guide = symbolic.get("edgeGuidance") or {}
    assert row["arm"] == "G" or not guide
    labels = [s for s in guide.get("diagnostics", []) if s.startswith("Coverage selector:")]
    match = SELECTOR.fullmatch(labels[0]) if len(labels) == 1 else None
    active, requested, evidence = match.groups() if match else (None, None, None)
    hint = active == requested == "HINT" and evidence == guide.get("evidenceStatus")
    counts = guide.get("selectionCounts") or {}
    row.update(status=symbolic.get("status"), stop=result["stop"], elapsedMs=result["elapsedMillis"],
               active=active, hint=hint, evidence=evidence, diagnostic=result.get("diagnostic"),
               diagnosticCodes=[d["code"] for d in symbolic.get("diagnostics", []) if isinstance(d, dict) and "code" in d],
               unresolved=stats.get("unresolvedHardQueries"), unknown=stats.get("unknownChecks"),
               failedChecks=stats.get("failedChecks"), checks=stats.get("checks"),
               pbtMs=result.get("pbtReceivedAtMillis"), pbtFailure=(concrete.get("failure") or {}).get("kind"),
               reroutes=counts.get("multiStateReroutes"), initialGoals=len(guide.get("initialGoals", [])),
               statementGoals=len(guide.get("initialStatementGoals", [])),
               completed=len(symbolic.get("completedInputs", [])), replayCount=len(result.get("symbolicInputReplays", [])),
               goalReplayCount=len(result.get("symbolicGoalReplays", [])),
               replayStatus=dict(Counter(e["status"] for e in guide.get("replays", []))))


def groups_for(checks, row, req, artifact):
    checks.verify_campaign_identity(req, artifact)
    diagnostics(row, req, artifact)
    result = artifact["result"]
    assert not checks.confirmed_original_violation(artifact), "Unexpected property verdict. Review this trial."
    sources = req["configuration"]["inputExportRequest"]["sources"]
    root = req["sourceRoot"]
    domains = [entry["domain"] for entry in req["property"]["inputs"]]
    stamps, goals = {}, []
    discarded = 0
    for field in ("symbolicInputReplays", "symbolicGoalReplays"):
        for event in result.get(field, []):
            candidate, native = event["candidate"], event["replay"]
            assert candidate["propertyId"] == req["property"]["id"]
            assert sorted(candidate["sources"], key=lambda s: s["module"]) == sorted(sources, key=lambda s: s["module"])
            stamp = event.get("nativeValidationFinishedAtMillis")
            timely = event["completedWithinDeadline"] and stamp is not None and 0 <= stamp <= BUDGET
            valid = timely and native["outcome"] == "HOLDS" and checks.native_coverage_matches(candidate, native)
            if not valid:
                if field == "symbolicGoalReplays":
                    discarded += 1
                continue
            hashes = native["coverage"]["identity"]["sourceSha256"]
            assert all(hashes.get(root + "/" + pin["module"]) == pin["sha256"] for pin in sources)
            if field == "symbolicGoalReplays":
                goals.append(dict(xs=decode(candidate["inputs"], domains), at=stamp, outcome="HOLDS", stream="goal"))
            elif event["predictedOutcomes"] == ["HOLDS"]:
                key = checks.input_key(candidate["inputs"])
                stamps[key] = min(stamp, stamps.get(key, stamp))

    batches, omissions = checks.replay_inputs(artifact)
    prefix, symbolic, prefix_keys = [], [], set()
    for batch in batches:
        is_prefix = batch["id"] == "pbt"
        assert batch["id"] in ("pbt", "symbolic")
        for e in batch["inputs"]:
            key = checks.input_key(e["inputs"])
            stamp = row["pbtMs"] if is_prefix else stamps.get(key)
            if e["admission"] != "ADMITTED" or stamp is None or not 0 <= stamp <= BUDGET:
                discarded += 1
                continue
            assert e["outcome"] == "HOLDS"
            value = dict(xs=decode(e["inputs"], domains), at=stamp, outcome="HOLDS", stream=batch["id"])
            if is_prefix:
                prefix_keys.add(key)
                prefix.append(value)
            else:
                symbolic.append(value)

    skipped = skipped_keys(checks, artifact, prefix_keys)
    omissions["symbolicUncheckedInputs"] -= len(skipped)
    assert min(omissions.values()) >= 0 and len(prefix) <= 160
    row.update(omissions=omissions, discarded=discarded, skipped=len(skipped), prefixSize=len(prefix),
               prefix=digest([e["xs"] for e in prefix]), symbolicCount=len(symbolic), crossings=len(goals))

    groups = [dict(name="pbt", inputs=prefix)] if prefix else []
    extra = sorted(symbolic + goals, key=lambda e: e["at"])
    groups.extend(dict(name=f"symbolic-{i}", inputs=[e]) for i, e in enumerate(extra))
    return groups


def bind(row, groups, records, universe):
    assert len(groups) == len(records)
    prefix, symbolic, first, witnesses = set(), set(), {}, {}
    hits = []
    for group, native in zip(groups, records):
        entries = group["inputs"]
        assert group["name"] == native["name"] and len(entries) == native["n"]
        assert not native["rejected"] and not native["failures"]
        edges = set(native["branches"])
        assert edges <= universe and sorted(edges) == native["branches"]
        assert native["hits"] == sorted(set(native["hits"]))
        assert all(1 <= i <= native["n"] for i in native["hits"])
        is_prefix = group["name"] == "pbt"
        assert is_prefix or len(entries) == 1
        stamp = entries[0]["at"]
        assert all(e["at"] == stamp and 0 <= e["at"] <= BUDGET for e in entries)
        if native["hits"]:
            hits.append((stamp, is_prefix, entries[native["hits"][0]-1]["xs"]))
        (prefix if is_prefix else symbolic).update(edges)
        for edge in sorted(edges):
            first[edge] = min(stamp, first.get(edge, stamp))
            if not is_prefix:
                witnesses.setdefault(edge, entries[0]["xs"])
    complete = row["arm"] == "U" or row["prefixSize"] == 160
    policy = row["arm"] != "G" or row["hint"]
    strict = (bool(groups) and policy and complete and row["exit"] == 0 and not row["watchdog"]
              and row["stop"] == "COMPLETED" and row["status"] == "NO_VIOLATION_REACHED"
              and row["unresolved"] == 0 and row["elapsedMs"] <= BUDGET and not row["pbtFailure"]
              and not row["discarded"] and not any(row["omissions"].values()))
    row.update(checked=bool(groups), strict=strict, branches=sorted(first), firstTimes=first,
               prefixBranches=sorted(prefix), symbolicBranches=sorted(symbolic), symbolicInputs=witnesses,
               hit=bool(hits), targetInput=min(hits)[2] if hits else None, targetMs=min(hits)[0] if hits else None,
               prefixTarget=any(p for _, p, _ in hits), symbolicTarget=any(not p for _, p, _ in hits))
    if not groups:
        row["error"] = "No timely confirmed input"
