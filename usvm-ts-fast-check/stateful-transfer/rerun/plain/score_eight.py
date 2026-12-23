"""Independently replay the standard fast-check and hybrid inputs from the #785 repeat."""
import argparse
from collections import Counter
import json
from pathlib import Path
import struct
import subprocess

from eight import planned, read, request_for
from analyze import SELECTOR
from evidence import tools
from frozen import archive, save, sha
from run import verify


def score(folder, job, expected, inputs, paths, out, jar, sites, *, native):
    record = dict(job, checked=False, strict=False, hit=None, branches=[], counts={})
    request = read(folder / "request.json")
    assert request == expected
    process = read(folder / "process.json")
    assert process["sha256"] == sha((folder / "request.json").read_bytes())
    assert process["hintSha256"] == jar and process["label"] == job["label"]
    record.update({k: process[k] for k in ("flags", "watchdog", "exit", "wallMs")})
    if not (folder / "campaign.json").exists():
        record["error"] = "no campaign"
        return record

    raw = (folder / "campaign.json").read_bytes()
    record["campaignSha256"] = sha(raw)
    assert record["campaignSha256"] == process["campaignSha256"]
    artifact = json.loads(raw)
    inputs.verify_campaign_identity(request, artifact)
    assert "inputSampling" not in artifact["configuration"]
    result = artifact["result"]
    symbolic = result.get("symbolic") or {}
    assert result["mode"] == request["mode"]
    guide = symbolic.get("edgeGuidance") or {}
    labels = [d for d in guide.get("diagnostics", []) if d.startswith("Coverage selector: ")]
    if labels:
        assert len(labels) == 1 and job["arm"] == "G"
        match = SELECTOR.fullmatch(labels[0])
        assert match and match.group(2) == "HINT" and match.group(3) == guide["evidenceStatus"]
        record["active"] = match.group(1)
        record["hint"] = record["active"] == "HINT"
    streams, omissions, late = inputs.admitted(artifact, request["configuration"]["timeoutMillis"])
    skipped = sum(r.get("deferredReplay") == "SKIPPED_PBT_DUPLICATE" for r in result.get("nativeReplayQueue", []))
    record.update(status=symbolic.get("status"), stop=result["stop"], elapsedMs=result["elapsedMillis"],
                  omissions=omissions, skipped=skipped, late=late, pbtMs=result.get("pbtReceivedAtMillis"),
                  pbtFailure=((result.get("concrete") or {}).get("failure") or {}).get("kind"),
                  unresolved=(symbolic.get("solverStatistics") or {}).get("unresolvedHardQueries"),
                  diagnostic=result.get("diagnostic"), counts={k: len(v) for k, v in streams.items()})
    prefix = streams["pbt"][:160]
    if len(prefix) == 160:
        record["prefix"] = sha(b"".join(struct.pack(">d", x) for r in prefix for x in r["xs"]))
    term = job["term"]
    _, _, spec = inputs.client("main", term)
    spec["mutate"] = False
    groups = [dict(name="prefix", inputs=prefix), dict(name="pbt", inputs=streams["pbt"])]
    extra = sorted(streams["symbolic"] + streams["crossing"], key=lambda e: e["at"])
    if job["arm"] == "P":
        assert not extra and not symbolic
    for index, item in enumerate(extra):
        groups.append(dict(name=f"symbolic-{index}", inputs=[item]))
    if not prefix and not extra:
        record["error"] = "no timely, admitted input"
        return record

    branch_sets = []
    hits = []
    for group in groups:
        cases = group["inputs"]
        assert all(t["outcome"] == "HOLDS" and 0 <= t["at"] <= 18000 for t in cases)
        branches = paths.branches(term, [e["xs"] for e in cases], sites)
        branch_sets.append(branches)
        hits.append([i for i, e in enumerate(cases, start=1) if inputs.hit(term, e["xs"])])

    if native:
        receipt = inputs.native(spec, groups, inputs.root)
        inputs.confirm(term, groups, receipt)
        assert receipt["conditions"] == sites
        for r, edges, expected_hits in zip(receipt["groups"], branch_sets, hits):
            assert not r["rejected"] and not r["failures"]
            assert r["branches"] == sorted(edges) and r["hits"] == expected_hits
        save(out / "receipts" / job["label"] / "receipt.json", receipt)

    first = {}
    additions = []
    for group, edges, target in zip(groups[1:], branch_sets[1:], hits[1:]):
        if not group["inputs"]:
            continue
        stamp = group["inputs"][0]["at"]
        for edge in edges:
            first[edge] = min(stamp, first.get(edge, stamp))
        if target:
            additions.append(dict(phase=group["name"], at=stamp))
    record.update(checked=True, hit=bool(additions), first=min(additions, key=lambda x: x["at"], default=None),
                  prefixBranches=sorted(branch_sets[0]), prefixTarget=bool(hits[0]), branches=sorted(first),
                  firstTimes=first)
    clean = dict(omissions)
    clean["symbolicUncheckedInputs"] = max(0, clean["symbolicUncheckedInputs"] - skipped)
    p_ok = (process["exit"], result["stop"]) in ((2, "DEADLINE"), (0, "COMPLETED"))
    g_ok = (process["exit"] == 0 and result["stop"] == "COMPLETED"
            and record["status"] == "NO_VIOLATION_REACHED"
            and symbolic.get("solverStatistics", {}).get("unresolvedHardQueries") == 0)
    record["strict"] = (record["elapsedMs"] <= 18000 and record["pbtFailure"] in (None, "timeout")
                        and not late and not any(clean.values()) and not process["watchdog"]
                        and (p_ok if job["arm"] == "P" else g_ok))
    return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("root", type=Path)
    parser.add_argument("--model-only", action="store_true")
    args = parser.parse_args()
    work = args.root / "plain/eight"
    out = work / ("preliminary" if args.model_only else "report")
    out.mkdir(exist_ok=args.model_only)
    jobs, _, jar = verify(work, args.base / "selectors/engine")
    node = read(Path(jobs[0]["request"]))["nodeExecutable"]
    deps = None if args.model_only else args.base / "selector-audit"
    rows, denominators = [], {}
    with archive(args.base / "directions/real/usvm-real-classes-v2.zip") as z:
        with tools(z, out, deps, node) as (inputs, paths):
            for job in planned(z):
                folder = work / job["label"]
                if args.model_only and not (folder / "process.json").exists():
                    continue
                sites = read(args.root / "real-controls/main" / (job["term"]+".json"))["receipt"]["conditions"]
                denominators[job["term"]] = 2 * len(sites)
                req = request_for(z, job, work, node)
                row = score(folder, job, req, inputs, paths, out, jar, sites, native=not args.model_only)
                rows.append(row)
                print(job["label"], row["counts"].get("pbt"), len(row["branches"]), row["hit"], row.get("error", ""))
    if args.model_only:
        print("Preliminary only", len(rows), Counter(r["arm"] for r in rows if r["hit"]))
        return
    assert len(rows) == 48 and sum(denominators.values()) == 348
    save(out / "runs.json", rows)
    save(out / "denominators.json", denominators)


if __name__ == "__main__":
    main()
