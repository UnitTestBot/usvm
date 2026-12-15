"""Native replay and matched comparisons for the 35 fresh #741 attempts."""
import argparse
from collections import defaultdict
import json
from pathlib import Path

from analyze import INVALID, admitted, checker, load_attempt, replay, score, summary
from external import ARCHIVE, archive, read, schedule
from study import STUDY, WAVES, opened, save, sha


def streams_for(checks, row, request, campaign):
    result = campaign["result"]
    symbolic = result.get("symbolic") or {}
    stats = symbolic.get("solverStatistics")
    if stats:
        assert stats["backend"] == request["solverType"] == "YICES"
        assert stats["timeoutMillis"] == 250 and stats["useSoftConstraints"]
        row.update(unknown=stats.get("unknownChecks"), predicate=stats.get("unresolvedPredicates"))
    if row["arm"] == "G":
        assert campaign["prioritizeNativeReplay"]
        guidance = symbolic.get("edgeGuidance")
        if guidance:
            assert guidance["prioritizeNativeReplay"]
            assert request["maxApproachReroutesPerGoal"] == campaign["maxApproachReroutesPerGoal"] == 4

            # The archived MIX limit counts approach turns. HINT never takes a MIX turn.
            diagnostics = guidance.get("diagnostics", [])
            hint = any("(requested HINT, evidence " in d for d in diagnostics)
            if hint:
                assert "maxApproachReroutesPerGoal applies only to MIX" in diagnostics
                assert guidance.get("maxApproachReroutesPerGoal") is None
                assert guidance.get("approachReroutes") is None
            else:
                assert guidance["maxApproachReroutesPerGoal"] == 4
    streams = admitted(checks, request, campaign, row)
    return {key: values for key, values in streams.items() if values}


def compare(left, right):
    if left["hit"] is None or right["hit"] is None:
        return None
    a, b = set(left["branches"]), set(right["branches"])
    return dict(target=int(left["hit"]) - int(right["hit"]), plus=sorted(a-b), minus=sorted(b-a))


def evaluate(z, checks, jobs, get_campaign, get_receipt):
    header, template = jobs[0]
    term = header["term"]
    rows, streams, groups = {}, {}, []
    for job, original in jobs:
        variant = job["variant"]
        row = rows[variant] = dict(job, checked=False, strict=False, hit=None, branches=[])
        try:
            request, campaign = get_campaign(job, original, row)
            streams[variant] = streams_for(checks, row, request, campaign)
            for part, values in streams[variant].items():
                groups.append(dict(name=f"{variant}/{part}", inputs=values))
        except INVALID as exc:
            row["error"] = f"{type(exc).__name__}: {exc}"

    prefixes = {}
    for wave in WAVES:
        variants = [wave + "-" + arm for arm in "PSG"]
        hashes = [rows[k].get("prefix") for k in variants]
        full = all(rows[k].get("counts", {}).get("pbt") == 160 for k in variants[1:])
        if full and None not in hashes and len(set(hashes)) == 1:
            prefixes[wave] = streams[variants[0]]["pbt"][:160]
            groups.append(dict(name=wave + "/prefix", inputs=prefixes[wave]))

    prop = template["property"]
    *_, yes, no = read(z, "targets.json")[term]
    spec = dict(root=template["sourceRoot"], pins=read(z, f"subjects/{term}/sources.json"),
                target=read(z, "positions.json")[term], method=prop["predicate"],
                domains=[p["domain"] for p in prop["inputs"]], witness=yes, negative=no, groups=groups, mutate=False)
    try:
        received = get_receipt(term, spec)
        assert len(received) == len(groups)
        for group in groups:
            item = received[group["name"]]
            assert item["n"] == len(group["inputs"])
    except INVALID as exc:
        for key in streams:
            rows[key]["error"] = f"Native replay failed: {type(exc).__name__}: {exc}"
        received = None

    for variant, events in streams.items():
        if received is None:
            break
        row = rows[variant]
        try:
            score(row, events, received)
        except INVALID as exc:
            row.update(checked=False, strict=False, hit=None, branches=[], error=f"{type(exc).__name__}: {exc}")

    effects = []
    for wave in WAVES:
        p, s, g = [rows[wave + "-" + arm] for arm in "PSG"]
        matched = wave in prefixes and all(r["checked"] for r in (p, s, g))
        prefix_hit = None
        if matched:
            prefix = received[wave + "/prefix"]
            assert not prefix["failures"] and not prefix["rejected"]
            prefix_hit = bool(prefix["hits"])
            assert prefix["branches"] == s["prefixBranches"] == g["prefixBranches"]
            assert prefix_hit == s["prefixTarget"] == g["prefixTarget"]
        effects.append(dict(slug=term, sampler=wave, matched=matched, prefixHit=prefix_hit,
                            G_P=compare(g, p), G_S=compare(g, s), S_P=compare(s, p)))
    return list(rows.values()), effects


def audit(z, checks, get_campaign, get_receipt):
    jobs = defaultdict(list)
    for job, original in schedule(z):
        jobs[job["term"]].append((job, original))
    rows, effects = [], []
    for batch in jobs.values():
        cases, paired = evaluate(z, checks, batch, get_campaign, get_receipt)
        rows.extend(cases)
        effects.extend(paired)
    assert len(rows) == 35 and len(effects) == 10
    return rows, effects


def report(rows, effects):
    shared = [r for r in rows if r["arm"] == "U"]
    assert len(shared) == 5
    result = dict(attempts=len(rows), matched=sum(e["matched"] for e in effects),
                  sharedU=dict(attempts=len(shared), hits=sum(r["hit"] is True for r in shared),
                               misses=sum(r["hit"] is False for r in shared),
                               noInput=sum(r["hit"] is None and r["checked"] for r in shared),
                               unavailable=sum(not r["checked"] for r in shared)),
                  flagged=sum(bool(r.get("flags")) for r in rows),
                  loadUnavailable=sum(bool(r.get("loadUnavailable")) or not r.get("samples") for r in rows))
    for wave in WAVES:
        selected = shared + [r for r in rows if r["arm"] != "U" and r["wave"] == wave]
        data = result[wave] = summary(selected, expected_pairs=5)
        # Unlike #714, #741 already includes validated goal crossings in the main outcome.
        del data["includingCrossings"]
        assert data["matched"]["pairs"] == sum(e["matched"] for e in effects if e["sampler"] == wave)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("study", "work", "engine", "output"):
        parser.add_argument(arg, type=Path)
    parser.add_argument("--node", default="node")
    args = parser.parse_args()
    work, engine, out = args.work.resolve(), args.engine.resolve(), args.output.resolve()
    pins = json.loads((work / "pins.json").read_bytes())
    assert pins["experiment"] == "external" and pins["external"] == ARCHIVE and pins["study"] == STUDY
    assert pins["jobs"] == sha((work / "jobs.jsonl").read_bytes())
    for name, digest in pins["imports"].items():
        assert sha((work / name).read_bytes()) == digest, name
    build = json.loads((work.parent / "build.json").read_bytes())
    hint = build["updated"]["usvm-ts-pbt.jar"]
    assert build["default"] == "HINT" and pins["libraries"]["usvm-ts-pbt.jar"] == hint
    out.mkdir(parents=True, exist_ok=False)

    def campaign(job, original, row):
        return load_attempt(work, job, original, row, hint)

    def receipt(term, spec):
        spec["root"] = str(work / spec["root"])
        return replay(spec, args.node, script, engine, out / "receipts" / (term + ".json"))

    with opened(args.study) as study, archive(study) as z:
        with checker(z, out, base="", modules=work / "node_modules") as (checks, script):
            rows, effects = audit(z, checks, campaign, receipt)
    save(out / "runs.json", rows)
    save(out / "effects.json", effects)
    result = report(rows, effects)
    result.update(requestArchive=ARCHIVE, hintSha256=hint, includesCrossings=True)
    save(out / "summary.json", result)
    print("Matched", result["matched"], "of 10, U shared once per project", result["sharedU"])
    for wave in WAVES:
        print(wave, result[wave]["matched"]["branches"]["counts"], "active G", result[wave]["activeG"])
    if any(not r["checked"] or r["arm"] == "G" and not r.get("hint") for r in rows):
        raise SystemExit(2)


if __name__ == "__main__":
    main()
