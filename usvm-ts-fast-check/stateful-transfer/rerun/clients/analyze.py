"""Independently replay new HINT inputs on the ten frozen clients. No historical scores are loaded."""
import argparse
from collections import Counter, defaultdict
from contextlib import contextmanager
import json
from pathlib import Path
import re
from statistics import median
import struct
import subprocess
import sys
import tempfile

from paired import summarize as paired_summary
from study import BASE, STUDY, WAVES, check_request, opened, paired_schedule, read, save, schedule, sha

SELECTOR = re.compile(r"Coverage selector: (\w+) \(requested (\w+), evidence (\w+)\)")
INVALID = (AssertionError, OSError, ValueError, KeyError, TypeError, AttributeError, IndexError,
           struct.error, subprocess.SubprocessError)


@contextmanager
def checker(z, directory, *, base=BASE, modules=None):
    # These two files are taken only from the verified archive, never from a run.
    with tempfile.TemporaryDirectory(dir=directory) as temp:
        root = Path(temp)
        for name in ["campaign_checks.py", "replay.cjs"]:
            (root / name).write_bytes(z.read(base + name))
        if modules is not None:
            (root / "node_modules").symlink_to(modules, target_is_directory=True)
        sys.path.insert(0, temp)
        try:
            import campaign_checks
            assert Path(campaign_checks.__file__).parent == root
            yield campaign_checks, root / "replay.cjs"
        finally:
            sys.path.pop(0)
            sys.modules.pop("campaign_checks", None)


def decode(values):
    assert all(v["kind"] == "number" and v["value"] == "finite" for v in values)
    return [struct.unpack(">d", bytes.fromhex(v["bits"]))[0] for v in values]


def admitted(checks, request, campaign, row):
    checks.verify_campaign_identity(request, campaign)
    result = campaign["result"]
    deadline = request["configuration"]["timeoutMillis"]
    guidance = (result.get("symbolic") or {}).get("edgeGuidance") or {}
    diagnostics = [d for d in guidance.get("diagnostics", []) if d.startswith("Coverage selector:")]
    match = SELECTOR.fullmatch(diagnostics[0]) if len(diagnostics) == 1 else None
    active, requested, evidence = match.groups() if match else (None, None, None)
    row.update(selector=diagnostics, active=active, requested=requested, evidence=guidance.get("evidenceStatus"))
    row["hint"] = active == requested == "HINT" and evidence == row["evidence"]
    assert bool(campaign.get("statementCoverageFeedback")) == (row["arm"] == "G")

    symbolic = result.get("symbolic") or {}
    concrete = result.get("concrete") or {}
    solver = symbolic.get("solverStatistics") or {}
    batches, omissions = checks.replay_inputs(campaign)
    row.update(stop=result["stop"], status=symbolic.get("status"), pbtMs=result.get("pbtReceivedAtMillis"),
               omissions=omissions, late=0, elapsedMs=result["elapsedMillis"], diagnostic=result.get("diagnostic"),
               symbolicDiagnostics=symbolic.get("diagnostics", []), pbtFailure=(concrete.get("failure") or {}).get("kind"),
               solverChecks=solver.get("checks"), unresolved=solver.get("unresolvedHardQueries"))
    times = {checks.input_key(r["candidate"]["inputs"]): r.get("nativeValidationFinishedAtMillis")
             for r in result.get("symbolicInputReplays", []) if r["completedWithinDeadline"]}
    streams = {}
    for batch in batches:
        part = batch["id"]
        assert part in ("pbt", "symbolic")
        events = streams[part] = []
        for item in batch["inputs"]:
            assert item["admission"] == "ADMITTED"
            if part == "pbt":
                at = row["pbtMs"]
            elif item["outcome"] == "HOLDS":
                at = times.get(checks.input_key(item["inputs"]))
            else:
                at = result.get("confirmationFinishedAtMillis")
            if at is None or not 0 <= at <= deadline:
                row["late"] += 1
                continue
            events.append(dict(xs=decode(item["inputs"]), outcome=item["outcome"], at=at))

    # HINT may validate a goal before completing its path. Record this separately.
    for event in result.get("symbolicGoalReplays", []):
        check, candidate = event["replay"], event["candidate"]
        at = event.get("nativeValidationFinishedAtMillis")
        timely = event["completedWithinDeadline"] and at is not None and 0 <= at <= deadline
        native = check["outcome"] == "HOLDS" and checks.native_coverage_matches(candidate, check)
        if not timely or not native:
            row["late"] += 1
            continue
        assert candidate["propertyId"] == result["propertyId"]
        assert candidate["sources"] == request["configuration"]["inputExportRequest"]["sources"]
        streams.setdefault("crossing", []).append(dict(xs=decode(candidate["inputs"]), outcome="HOLDS", at=at))

    row["counts"] = {name: len(items) for name, items in streams.items()}
    first = streams.get("pbt", [])[:160]
    if len(first) == 160:
        bits = b"".join(struct.pack(">d", v) for item in first for v in item["xs"])
        row["prefix"] = sha(bits)
    row["firstNativeMs"] = min((e["at"] for e in streams.get("symbolic", [])), default=None)
    return streams


def score(row, streams, groups):
    hits, edges = [], set()
    pilot = row["panel"] == "external"
    key = row["variant"] if pilot else f"{row['seed']}/{row['mode']}"
    for part, values in streams.items():
        item = groups[f"{key}/{part}"]
        assert item["n"] == len(values)
        assert not item["rejected"] and not item["failures"]
        if part == "crossing" and not pilot:
            # #714 did not count partial-path goal checks. Keep the sensitivity result separate.
            row["crossing"] = dict(branches=item["branches"], hit=bool(item["hits"]))
            continue
        edges.update(item["branches"])
        for index in item["hits"]:
            hits.append(dict(phase=part, index=index, at=values[index-1]["at"]))
        if part == "pbt":
            row["prefixBranches"] = item["branches"] if row["arm"] in "SG" else None
            row["prefixTarget"] = bool(item["hits"]) if row["arm"] in "SG" else None
    row.update(checked=True, hit=bool(hits), branches=sorted(edges), first=min(hits, key=lambda x: x["at"], default=None))
    if pilot:
        # The external pilot included timely goal replays and distinguished missing input from a miss.
        if not any(streams.values()):
            row["hit"] = None
        row["firstByPhase"] = {part: min(groups[f"{key}/{part}"]["hits"]) for part in streams
                               if groups[f"{key}/{part}"]["hits"]}
        times = (e["at"] for part in ("symbolic", "crossing") for e in streams.get(part, []))
        row["firstNativeMs"] = min(times, default=None)
    row["strict"] = (row["elapsedMs"] <= 18000 and not row["late"] and not sum(row["omissions"].values())
                     and row["pbtFailure"] in (None, "timeout") and row["stop"] != "EXECUTION_FAILURE"
                     and (row["arm"] == "P" or row["status"] == "NO_VIOLATION_REACHED"))


def load_attempt(work, job, original, row, hint):
    folder = work / job["label"]
    body = (folder / "request.json").read_bytes()
    request = json.loads(body)
    check_request(work, job, original, request)
    process = json.loads((folder / "process.json").read_bytes())
    row.update({k: process.get(k) for k in ("exit", "watchdog", "wallMs", "workers", "error")})
    if job["panel"] == "external":
        row.update({k: process.get(k) for k in ("flags", "samples", "loadUnavailable")})
        assert row["workers"] == 1
    assert all(process[k] == v for k, v in job.items())
    assert process["hintSha256"] == hint and process["sha256"] == sha(body)
    data = (folder / "campaign.json").read_bytes()
    assert process["campaignSha256"] == sha(data)
    row["campaignSha256"] = sha(data)
    if row["watchdog"] or row["exit"] not in (0, 1, 2):
        raise ValueError("Abnormal process exit")
    return request, json.loads(data)


def replay(spec, node, script, engine, receipt_path):
    receipt_path.parent.mkdir(parents=True, exist_ok=True)
    spec_path = script.parent / "spec.json"
    spec_path.write_text(json.dumps(spec, allow_nan=False))
    command = [node, str(script), str(engine / "arithmetic"), str(spec_path), str(receipt_path)]
    subprocess.run(command, timeout=120, check=True)
    receipt = json.loads(receipt_path.read_bytes())
    assert receipt["node"] == "v22.23.1" and receipt["typescript"] == "5.9.2"
    assert receipt["target"] == spec["target"] and receipt["text"] == spec["target"]["text"]
    assert receipt["positive"]["hit"] and not receipt["mutations"]
    by_name = {g["name"]: g for g in receipt["groups"]}
    assert len(by_name) == len(spec["groups"])
    return by_name


def audit_case(z, work, output, engine, node, checks, script, jobs, hint):
    """Batch only the post-campaign audit. The native checker creates fresh modules per group."""
    header, template = jobs[0]
    panel, term = header["panel"], header["term"]
    case, = [x for x in read(z, panel + "/manifest.json") if x["id"] == term]
    target, = [x["location"] for x in read(z, panel + "/native.json")["results"] if x["id"] == term]
    groups, streams, rows = [], {}, []
    for job, original in jobs:
        row = dict(job, project=case["project"], checked=False, strict=False, branches=[], hit=False)
        rows.append(row)
        try:
            request, campaign = load_attempt(work, job, original, row, hint)
            rows_by_stream = admitted(checks, request, campaign, row)
            streams[job["label"]] = rows_by_stream
            for name, values in rows_by_stream.items():
                groups.append(dict(name=f"{job['seed']}/{job['mode']}/{name}", inputs=values))
        except INVALID as exc:
            row["error"] = f"{type(exc).__name__}: {exc}"

    if not streams:
        return rows

    prop = template["property"]
    spec = dict(root=str(work / template["sourceRoot"]), pins=case["sourceSha256"], target=target,
                domains=[x["domain"] for x in prop["inputs"]], method=prop["predicate"],
                witness=case["witness"], negative=case["nonWitness"], mutate=False, groups=groups)
    receipt_path = output / "receipts" / panel / (term + ".json")
    by_name = replay(spec, node, script, engine, receipt_path)
    for row in rows:
        if row["label"] in streams:
            try:
                score(row, streams[row["label"]], by_name)
            except INVALID as exc:
                row["error"] = f"{type(exc).__name__}: {exc}"
    return rows


def metrics(cases):
    results = dict(pairs=len(cases))
    for field in ("branches", "hit"):
        values = {}
        for arm in "BPUSG":
            events = set()
            for (term, seed), arms in cases.items():
                obs = arms[arm]
                sites = obs["branches"] if field == "branches" else ([1] if obs["hit"] else [])
                events.update((term, seed, site) for site in sites)
            values[arm] = events

        contrast = {}
        for left, right in ("PU", "SP", "SU", "GP", "GU", "GS", "SB", "GB"):
            a, b = values[left], values[right]
            contrast[left + "-" + right] = dict(added=len(a-b), lost=len(b-a), common=len(a&b))
        results[field] = dict(counts={k: len(v) for k, v in values.items()},
                              pooled={k: len({(t, s) for t, _, s in v}) for k, v in values.items()},
                              contrast=contrast)
    return results


def time_to_target(matched):
    """Batch completion is an upper bound only. Never time an individual draw in P."""
    gaps = []
    overlaps = 0
    deltas = {"prefix": {"S": [], "G": []}, "afterPrefix": {"S": [], "G": []}}
    for arms in matched.values():
        overlap = set(arms["B"]["branches"]) & set(arms["U"]["branches"])
        if overlap:
            latest_batch = max(arms[k]["pbtMs"] for k in "SG")
            gaps.append(arms["U"]["firstNativeMs"] - latest_batch)
            overlaps += len(overlap)

        common_target = all(arms[k]["hit"] for k in "USG")
        if not common_target:
            continue
        phase = "prefix" if arms["B"]["hit"] else "afterPrefix"
        for arm in "SG":
            delta = arms[arm]["first"]["at"] - arms["U"]["first"]["at"]
            deltas[phase][arm].append(delta)

    contrasts = {}
    for phase, by_arm in deltas.items():
        contrasts[phase] = {
            arm + "-U": dict(pairs=len(ms), earlier=sum(x < 0 for x in ms), equal=ms.count(0),
                             later=sum(x > 0 for x in ms), medianDifferenceMs=median(ms) if ms else None)
            for arm, ms in by_arm.items()
        }
    return dict(commonOutcomes=overlaps, pairsWithCommonOutcomes=len(gaps),
                prefixEarlierGuaranteed=sum(x > 0 for x in gaps),
                minimumLowerBoundMs=min(gaps, default=None), commonTargets=contrasts)


def summary(rows, *, expected_pairs=30):
    cases = defaultdict(dict)
    for r in rows:
        cases[r["term"], r["seed"]][r["arm"]] = r
    assert len(cases) == expected_pairs and all(set(g) == set("PUSG") for g in cases.values())
    matched, strict, hint = {}, {}, {}
    for key, arms in cases.items():
        s = arms["S"]
        arms["B"] = dict(branches=s.get("prefixBranches") or [], hit=bool(s.get("prefixTarget")))
        prefixes = [arms[k].get("prefix") for k in "PSG"]
        full = all(arms[k].get("counts", {}).get("pbt") == 160 for k in "SG")
        equal = all(arms[k]["checked"] for k in "PSG") and None not in prefixes and len(set(prefixes)) == 1
        if full and equal:
            matched[key] = arms
            if all(arms[k]["strict"] for k in "PUSG"):
                strict[key] = arms
            if arms["G"].get("hint"):
                hint[key] = arms

    status = {}
    for arm in "PUSG":
        attempts = [r for r in rows if r["arm"] == arm]
        times = [r["wallMs"] for r in attempts if r.get("wallMs") is not None]
        status[arm] = dict(attempts=len(attempts), checked=sum(r["checked"] for r in attempts),
                           strict=sum(r["strict"] for r in attempts), medianWallMs=median(times) if times else None,
                           failures=sum(bool(r.get("error")) for r in attempts),
                           statuses=Counter(r.get("status") or r.get("stop") or "unavailable" for r in attempts))
    active = Counter(r.get("active") or "unavailable" for r in rows if r["arm"] == "G")
    expanded = {}
    for key, arms in cases.items():
        expanded[key] = {}
        for arm, obs in arms.items():
            crossing = obs.get("crossing", {}) if obs.get("checked") else {}
            sites = sorted(set(obs["branches"]) | set(crossing.get("branches", [])))
            expanded[key][arm] = dict(branches=sites, hit=obs["hit"] or bool(crossing.get("hit")))
    return dict(allAttempts=metrics(cases), includingCrossings=metrics(expanded),
                matched=metrics(matched), matchedActiveHint=metrics(hint),
                strict=metrics(strict), statuses=status, activeG=active, matchedTiming=time_to_target(matched),
                unmatched=[dict(term=t, seed=s) for t, s in cases if (t, s) not in matched])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("study", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("engine", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--node", default="node")
    args = parser.parse_args()
    work, engine, out = args.work.resolve(), args.engine.resolve(), args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    build = json.loads((work.parent / "build.json").read_bytes())
    assert build["default"] == "HINT"
    hint = build["updated"]["usvm-ts-pbt.jar"]
    pins = json.loads((work / "pins.json").read_bytes())
    if pins.get("experiment") == "external":
        raise SystemExit("Use analyze_external.py for #741")
    assert pins["study"] == STUDY and pins["libraries"]["usvm-ts-pbt.jar"] == hint
    assert pins["jobs"] == sha((work / "jobs.jsonl").read_bytes())
    paired = pins.get("experiment") == "paired"
    rows = []
    with opened(args.study) as z, checker(z, out) as (checks, script):
        jobs = defaultdict(list)
        requests = paired_schedule(z) if paired else schedule(z)
        for job, request in requests:
            jobs[job["wave"], job["term"]].append((job, request))
        for batch in jobs.values():
            try:
                rows.extend(audit_case(z, work, out, engine, args.node, checks, script, batch, hint))
            except INVALID as exc:
                header = batch[0][0]
                cases = read(z, header["panel"] + "/manifest.json")
                project, = [x["project"] for x in cases if x["id"] == header["term"]]
                for job, _ in batch:
                    rows.append(dict(job, project=project, checked=False, strict=False, branches=[], hit=False,
                                     error=f"Native replay failed: {type(exc).__name__}: {exc}"))

    assert len(rows) == (120 if paired else 240)
    save(out / "runs.json", rows)
    report = dict(source="fresh HINT CLI campaigns", requestArchive=STUDY, hintSha256=hint)
    if paired:
        data = report["paired"] = paired_summary(rows)
        print("Paired", data["all"]["n"], "matched", data["matched"]["n"], "active G", data["activeG"])
        print("Matched targets", data["matched"]["target"], "branches", data["matched"]["branches"])
    else:
        for wave in WAVES:
            report[wave] = summary([r for r in rows if r["wave"] == wave])
            data = report[wave]
            print(wave, "scheduled", data["allAttempts"]["branches"]["counts"], "matched", data["matched"]["pairs"],
                  data["matched"]["branches"]["counts"], "active G", data["activeG"])
    save(out / "summary.json", report)
    if any(not r["checked"] or r["arm"] == "G" and not r.get("hint") for r in rows):
        raise SystemExit(2)


if __name__ == "__main__":
    main()
