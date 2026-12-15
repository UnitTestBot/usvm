"""Score all 45 S/G pairs, preserving missing, incomplete and failed attempts."""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
import subprocess

from evidence import controls, tools
from frozen import ARCHIVE, PANELS, archive, check_request, original, read, save, schedule, sha

BASELINES = ("PBT160", "PBT10000")
SELECTOR = re.compile(r"Coverage selector: (\w+) \(requested (\w+), evidence (\w+)\)")


def extract(row, request, artifact, ref, inputs, paths, *, historical=False, policy="HINT"):
    result = artifact["result"]
    symbolic = result.get("symbolic") or {}
    solver = symbolic.get("solverStatistics") or {}
    guidance = symbolic.get("edgeGuidance") or {}
    selector = [s for s in guidance.get("diagnostics", []) if s.startswith("Coverage selector:")]
    match = SELECTOR.fullmatch(selector[0]) if len(selector) == 1 else None
    active, requested, evidence = match.groups() if match else (None, None, None)
    is_guided = row["arm"] == "G"
    policy_ok = not is_guided or historical or (
        requested == policy and active == policy and evidence == guidance.get("evidenceStatus")
    )

    row.update(stop=result.get("stop"), status=symbolic.get("status"), elapsedMs=result.get("elapsedMillis"),
               diagnostics=symbolic.get("diagnostics", []), failure=result.get("diagnostic"),
               checks=solver.get("checks"), unknown=solver.get("unknownChecks"),
               unresolved=solver.get("unresolvedHardQueries"), completed=len(symbolic.get("completedInputs", [])),
               replays=len(result.get("symbolicInputReplays", [])), crossings=len(result.get("symbolicGoalReplays", [])),
               skipped=sum(q.get("deferredReplay") == "SKIPPED_PBT_DUPLICATE" for q in result.get("nativeReplayQueue", [])),
               evidence=guidance.get("evidenceStatus"), selector=selector, active=active, policyOk=policy_ok,
               selectionCounts=guidance.get("selectionCounts"))

    inputs.verify_campaign_identity(request, artifact)
    for field in ("statementCoverageFeedback", "prioritizeNativeReplay", "skipKnownPbtInputs", "maxApproachReroutesPerGoal"):
        assert artifact.get(field, False) == request.get(field, False), field
    if solver:
        assert solver["backend"] == "YICES" and solver["timeoutMillis"] == 250 and solver["useSoftConstraints"]

    streams, missing, late = inputs.admitted(artifact, request["configuration"]["timeoutMillis"])
    prefix = streams["pbt"]
    digest = inputs.digest([entry["xs"] for entry in prefix])
    row.update(omissions=missing, late=late, pbt=len(prefix), digest=digest, pbtMs=result.get("pbtReceivedAtMillis"))
    if len(prefix) != 160 or digest != ref["digest"]:
        raise ValueError("Mismatched or incomplete admitted PBT prefix")

    extra = sorted(streams["symbolic"] + streams["crossing"], key=lambda e: e["at"])
    events = []
    initial = set(ref["PBT160"]["branches"])
    seen = initial.copy()
    target = ref["PBT160"]["target"]
    for entry in extra:
        branches = paths.branches(row["term"], [entry["xs"]], ref["conditions"])
        hit = inputs.hit(row["term"], entry["xs"])
        events.append(dict(**entry, branches=sorted(branches), added=sorted(branches - seen), target=hit))
        seen.update(branches)
        target |= hit

    row.update(events=events, branches=sorted(seen), target=target, added=sorted(seen - initial))
    valid = all(e["outcome"] == "HOLDS" for e in prefix + extra)
    if not valid:
        raise ValueError("Unexpected property outcome retained for separate inspection")
    return prefix


def native_replay(row, prefix, ref, inputs):
    """Original and instrumented modules twice. Exercise each new input in isolation."""
    _, prop, spec = inputs.client(row["panel"], row["term"])
    spec["mutate"] = False
    batches = [dict(name="prefix", inputs=prefix)]
    for index, event in enumerate(row["events"], start=1):
        for value, arg in zip(event["xs"], prop["inputs"]):
            assert arg["domain"]["min"] <= value <= arg["domain"]["max"]
        batches.append(dict(name=str(index), inputs=[dict(xs=event["xs"], outcome=event["outcome"])]))

    receipt = inputs.native(spec, batches, inputs.root)
    inputs.confirm(row["term"], batches, receipt)
    assert receipt["conditions"] == ref["conditions"]
    for group, expected in zip(receipt["groups"], [ref["PBT160"], *row["events"]]):
        assert not group["failures"] and not group["rejected"]
        assert group["branches"] == expected["branches"] and bool(group["hits"]) == expected["target"]
    return receipt


def run_cell(z, work, output, job, ref, inputs, paths, *, native, hint, policy="HINT", sources=None):
    row = {name: job[name] for name in ("label", "panel", "term", "i", "seed", "arm")}
    row.update(eligible=False, strict=False)
    folder = work / row["label"]
    try:
        request_blob = (folder / "request.json").read_bytes()
        request = json.loads(request_blob)
        check_request(z, job, request, work=sources or work)
        process = json.loads((folder / "process.json").read_bytes())
        row.update({name: process.get(name) for name in ("exit", "flags", "watchdog", "wallMs", "loadUnavailable")})
        assert process["label"] == row["label"] and process["sha256"] == sha(request_blob)
        assert process["hintSha256"] == hint, "Different HINT build"
        raw = (folder / "campaign.json").read_bytes()
        row["campaignSha256"] = sha(raw)
        assert process.get("campaignSha256") == row["campaignSha256"], "Campaign changed after exit"
        prefix = extract(row, request, json.loads(raw), ref, inputs, paths, policy=policy)
        if native:
            receipt = native_replay(row, prefix, ref, inputs)
            save(output / "receipts" / row["label"] / "receipt.json", receipt)
        row["eligible"] = row["policyOk"] and not row["watchdog"] and row["exit"] in (0, 2)
        row["strict"] = (row["eligible"] and row["exit"] == 0 and row["status"] == "NO_VIOLATION_REACHED"
                         and row["stop"] == "COMPLETED" and row["unresolved"] == 0)
    except (OSError, AssertionError, KeyError, ValueError, TypeError, IndexError, subprocess.SubprocessError) as exc:
        row["error"] = f"{type(exc).__name__}: {exc}"
    return row


def summarize(rows, reference, panel):
    """Count source outcomes within each client and seed before pooling across three seeds."""
    cases = {key: {k: ref[k] for k in BASELINES} for key, ref in reference.items() if key[0] == panel}
    assert len(cases) == PANELS[panel]
    for row in rows:
        if row["panel"] == panel:
            cases[panel, row["term"], row["seed"]][row["arm"]] = row
    pairs = []
    for (_, term, seed), case in sorted(cases.items()):
        paired = all(case[arm]["eligible"] for arm in "SG")
        detail = dict(term=term, seed=seed, paired=paired, deltas={})
        for arm in (*BASELINES, "S", "G"):
            item = case[arm]
            detail[arm] = len(item["branches"]) if item.get("eligible", True) else None
        if paired:
            for left, right in (("S", "PBT160"), ("G", "PBT160"), ("S", "PBT10000"), ("G", "PBT10000"), ("G", "S")):
                a, b = set(case[left]["branches"]), set(case[right]["branches"])
                detail["deltas"][left + "-" + right] = dict(added=sorted(a-b), lost=sorted(b-a))
        pairs.append(detail)

    common = [pair for pair in pairs if pair["paired"]]
    totals = {}
    for name in (*BASELINES, "S", "G"):
        available = [(term, item[name]) for (_, term, _), item in cases.items() if item[name].get("eligible", True)]
        outcomes = {(term, edge) for term, row in available for edge in row["branches"]}
        totals[name] = dict(eligible=len(available), pooled=len(outcomes),
                            sum=sum(len(row["branches"]) for _, row in available),
                            targets=sum(row["target"] for _, row in available),
                            sumOnPairs=sum(pair[name] for pair in common))

    contrast = {}
    for key in common[0]["deltas"] if common else []:
        by_client = {}
        for pair in common:
            by_client.setdefault(pair["term"], []).append(pair["deltas"][key])
        stable = {}
        for term, differences in by_client.items():
            shared = set.intersection(*(set(d["added"]) for d in differences))
            if len(differences) == 3 and shared and not any(d["lost"] for d in differences):
                stable[term] = sorted(shared)
        diffs = [pair["deltas"][key] for pair in common]
        contrast[key] = dict(added=sum(len(d["added"]) for d in diffs), lost=sum(len(d["lost"]) for d in diffs),
                             strictWins=sum(bool(d["added"]) and not d["lost"] for d in diffs), stable=stable)

    diagnostics = {}
    for arm in "SG":
        group = [r for r in rows if r["panel"] == panel and r["arm"] == arm]
        diagnostics[arm] = dict(status=Counter(r.get("status") or "unavailable" for r in group),
                                strict=sum(r["strict"] for r in group), errors=sum("error" in r for r in group),
                                selectors=Counter(r.get("active") or "none" for r in group),
                                flagged=sum(bool(r.get("flags")) for r in group),
                                unresolved=sum(bool(r.get("unresolved")) for r in group),
                                solverChecks=sum(r.get("checks") or 0 for r in group),
                                nativeChecks=sum((r.get("replays") or 0)+(r.get("crossings") or 0) for r in group))
    return dict(planned=len(cases), paired=len(common), totals=totals, contrast=contrast,
                diagnostics=diagnostics, pairs=pairs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--deps", type=Path, help="Directory with TypeScript and shallowequal tarballs")
    parser.add_argument("--node", default="node")
    parser.add_argument("--controls", type=Path, help="Output of controls.py. Defaults to archived controls.")
    parser.add_argument("--model-only", action="store_true", help="Offline cross-check, no independent Node validation")
    args = parser.parse_args()
    if not args.model_only and not args.deps:
        parser.error("Native validation requires --deps")

    work, out = args.work.resolve(), args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    build = json.loads((work.parent / "build.json").read_bytes())
    hint = build["updated"]["usvm-ts-pbt.jar"]
    assert build["default"] == "HINT" and hint != build["base"]["usvm-ts-pbt.jar"]
    deps = None if args.model_only else args.deps
    with archive(args.archive) as z, tools(z, out, deps, args.node) as (inputs, paths):
        refs = controls(z, args.controls)
        rows = []
        for job in schedule(z):
            ref = refs[job["panel"], job["term"], job["seed"]]
            row = run_cell(z, work, out, job, ref, inputs, paths, native=not args.model_only, hint=hint)
            rows.append(row)
            if not row["eligible"]:
                print(row["label"], row.get("error", row.get("selector")), flush=True)

    save(out / "runs.json", rows)
    summary = dict(archive=ARCHIVE, hintSha256=hint, controls="fresh" if args.controls else "archived",
                   verification="model-only" if args.model_only else "native-and-model")
    for panel in PANELS:
        result = summarize(rows, refs, panel)
        save(out / f"{panel}-pairs.json", result.pop("pairs"))
        summary[panel] = result
        print(panel, result["paired"], "/", result["planned"], result["totals"], flush=True)
    save(out / "summary.json", summary)
    if any(not r["eligible"] for r in rows):
        raise SystemExit(2)


if __name__ == "__main__":
    main()
