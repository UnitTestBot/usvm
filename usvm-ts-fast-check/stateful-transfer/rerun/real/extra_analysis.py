"""Independently check P/H, verify the S/G report, and compare all four arms of #785."""
import argparse
import json
from pathlib import Path
import subprocess

from analyze import SELECTOR, extract, native_replay, run_cell
from evidence import controls, tools
from extra import jobs_extra, verify_request
from frozen import ARCHIVE, PANELS, archive, save, schedule, sha
from timing_extra import summarize


def load(file):
    return json.loads(file.read_bytes())


def score_pbt(row, request, artifact, ref, inputs, paths, *, native):
    """P reports one time for every received input. Never infer earlier per-input times."""
    inputs.verify_campaign_identity(request, artifact)
    result = artifact["result"]
    streams, missing, late = inputs.admitted(artifact, request["configuration"]["timeoutMillis"])
    assert not streams["symbolic"] and not streams["crossing"] and not result.get("symbolic")
    batch = streams["pbt"]
    prefix = batch[:160]
    digest = inputs.digest([entry["xs"] for entry in prefix])
    row.update(pbt=len(batch), pbtMs=result.get("pbtReceivedAtMillis"), digest=digest,
               elapsedMs=result.get("elapsedMillis"), late=late, omissions=missing,
               stop=result.get("stop"), events=[], policyOk=True, skipped=0,
               concreteStatus=result.get("concrete", {}).get("status"))
    if len(prefix) != 160 or digest != ref["digest"]:
        raise ValueError("Incomplete or mismatched PBT prefix")
    if not all(e["outcome"] == "HOLDS" for e in batch):
        raise ValueError("Unexpected outcome in a PBT batch")

    term = row["term"]
    _, prop, spec = inputs.client(row["panel"], term)
    for entry in batch:
        assert len(entry["xs"]) == len(prop["inputs"])
        for x, arg in zip(entry["xs"], prop["inputs"]):
            assert x.is_integer() and arg["domain"]["min"] <= x <= arg["domain"]["max"]

    def union(entries):
        return paths.branches(term, [e["xs"] for e in entries], ref["conditions"])

    initial = union(prefix)
    assert initial == set(ref["PBT160"]["branches"])
    branches = union(batch)
    row.update(branches=sorted(branches), added=sorted(branches - initial),
               target=any(inputs.hit(term, e["xs"]) for e in batch))
    if not native:
        return None

    spec["mutate"] = False
    batches = [dict(name="prefix", inputs=prefix), dict(name="full", inputs=batch)]
    receipt = inputs.native(spec, batches, inputs.root)
    inputs.confirm(term, batches, receipt)
    assert receipt["conditions"] == ref["conditions"]
    for group, expected in zip(receipt["groups"], [ref["PBT160"], row]):
        assert not group["failures"] and not group["rejected"]
        assert group["branches"] == expected["branches"] and bool(group["hits"]) == expected["target"]
    return receipt


def score_hint(row, request, artifact, ref, inputs, paths, *, native):
    prefix = extract(row, request, artifact, ref, inputs, paths)
    selectors = row["selector"]
    match = SELECTOR.fullmatch(selectors[0]) if len(selectors) == 1 else None
    row["policyOk"] = bool(match and match.groups() == ("HINT", "HINT", row["evidence"]))
    return native_replay(row, prefix, ref, inputs) if native else None


def extra_cell(z, work, output, job, ref, inputs, paths, *, native, hint):
    row = {name: job[name] for name in ("label", "panel", "term", "i", "seed", "arm")}
    row.update(eligible=False, strict=False)
    folder = work / job["label"]
    try:
        raw = (folder / "request.json").read_bytes()
        request = json.loads(raw)
        verify_request(z, job, work, request)
        process = load(folder / "process.json")
        row.update({name: process.get(name) for name in ("exit", "flags", "watchdog", "wallMs", "loadUnavailable")})
        assert process["label"] == job["label"] and process["sha256"] == sha(raw)
        assert process["hintSha256"] == hint, "Different HINT build"
        data = (folder / "campaign.json").read_bytes()
        row["campaignSha256"] = sha(data)
        assert row["campaignSha256"] == process["campaignSha256"]
        score = score_pbt if job["arm"] == "P" else score_hint
        receipt = score(row, request, json.loads(data), ref, inputs, paths, native=native)
        if native:
            save(output / "receipts" / job["label"] / "receipt.json", receipt)
        row["eligible"] = row["policyOk"] and not row["watchdog"] and row["exit"] in (0, 2)
        if job["arm"] == "P":
            # In the source study all budget-limited P campaigns returned exit 2.
            expected = (row["exit"], row["stop"]) in ((2, "DEADLINE"), (0, "COMPLETED"))
        else:
            expected = (row["exit"] == 0 and row["stop"] == "COMPLETED"
                        and row["status"] == "NO_VIOLATION_REACHED" and row["unresolved"] == 0)
        row["strict"] = row["eligible"] and expected
    except (OSError, AssertionError, KeyError, ValueError, TypeError, IndexError, subprocess.SubprocessError) as exc:
        row["error"] = f"{type(exc).__name__}: {exc}"
    return row


def primary_cell(z, primary, output, job, ref, inputs, paths, *, native, hint, existing):
    # Reuse completed native validations only after checking their inputs against the current campaigns.
    previous = existing.get(job["label"])
    repeat_native = native and (previous is None or not previous["eligible"])
    row = run_cell(z, primary, output, job, ref, inputs, paths, native=repeat_native, hint=hint)
    if previous is not None and previous["eligible"] and previous != row:
        raise ValueError(f"Current S/G evidence disagrees with supplied report for {job['label']}")
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("primary", type=Path, help="Prepared S/G directory")
    parser.add_argument("extra", type=Path, help="Prepared P/H directory")
    parser.add_argument("output", type=Path, help="A fresh analysis directory")
    parser.add_argument("--primary-report", type=Path, help="Reuse verified native S/G receipts")
    parser.add_argument("--controls", type=Path, help="Fresh output of controls.py")
    parser.add_argument("--deps", type=Path)
    parser.add_argument("--node", default="node")
    parser.add_argument("--model-only", action="store_true", help="Offline preliminary analysis without Node")
    args = parser.parse_args()
    if not args.deps and not args.model_only:
        parser.error("Supply --deps for native confirmation or --model-only for a preliminary analysis")

    primary, extra = args.primary.resolve(), args.extra.resolve()
    assert __debug__ and primary.parent == extra.parent
    assert load(extra / "pins.json")["primaryJobs"] == sha((primary / "jobs.jsonl").read_bytes())
    build = load(primary.parent / "build.json")
    hint = build["updated"]["usvm-ts-pbt.jar"]
    assert build["default"] == "HINT" and hint != build["base"]["usvm-ts-pbt.jar"]
    native = not args.model_only
    status = "native-and-model" if native else "model-only"
    existing = {}
    if args.primary_report:
        old = load(args.primary_report / "summary.json")
        assert old["archive"] == ARCHIVE and old["hintSha256"] == hint
        assert not native or old["verification"] == "native-and-model"
        existing = {r["label"]: r for r in load(args.primary_report / "runs.json")}
        assert len(existing) == 90

    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    deps = args.deps if native else None
    with archive(args.archive) as z, tools(z, out, deps, args.node) as (inputs, paths):
        refs = controls(z, args.controls)
        rows = []
        for job in schedule(z):
            ref = refs[job["panel"], job["term"], job["seed"]]
            rows.append(primary_cell(z, primary, out, job, ref, inputs, paths, native=native,
                                     hint=hint, existing=existing))
        for job in jobs_extra(z):
            ref = refs[job["panel"], job["term"], job["seed"]]
            row = extra_cell(z, extra, out, job, ref, inputs, paths, native=native, hint=hint)
            rows.append(row)
            if not row["eligible"]:
                print(row["label"], row.get("error", row.get("selector")), flush=True)

    summary = dict(archive=ARCHIVE, hintSha256=hint, verification=status,
                   controls="fresh" if args.controls else "archived", budget_ms=18000,
                   clock="Campaign timestamps. P supplies only a shared batch time.")
    for panel in PANELS:
        summary[panel] = summarize(out, rows, refs, panel)
        result = summary[panel]
        print(panel, result["cases"], "cases. Matched sets", result["sameSets"],
              "G minus S", result["timing"]["G-S"]["last"], flush=True)
    save(out / "runs.json", rows)
    save(out / "summary.json", summary)
    if any(not row["eligible"] for row in rows):
        raise SystemExit(2)


if __name__ == "__main__":
    main()
