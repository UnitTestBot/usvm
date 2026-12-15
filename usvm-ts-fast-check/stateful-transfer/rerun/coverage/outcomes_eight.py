"""Audit #785 HINT runs against archived 18 s Node controls. Pass --replay for native validation."""
import argparse
import json
from pathlib import Path
import struct
import subprocess
import sys
from tempfile import gettempdir

from campaign import ARMS, N, inspect, inspect_artifact, read, requests, sha

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "plain"))
import fast
from compare import paired
from score_eight import archive, planned, request_for, save, score, tools


def direct(folder, job, inputs, paths, sites):
    folder = folder / job["label"]
    process = read(folder / "process.json")
    data = (folder / "result.json").read_bytes()
    assert process["exit"] == 0 and process["request"] == job["sha256"] and process["result"] == sha(data)
    spec = fast.specification(inputs, job)
    assert read(folder / "spec.json") == spec
    raw, receipt = json.loads(data), read(folder / "receipt.json")
    assert raw["seed"] == job["seed"] and raw["budget"] == fast.BUDGET
    assert (raw["node"], raw["fastCheck"], raw["typescript"]) == ("v22.23.1", "4.9.0", "5.9.2")
    assert receipt["node"] == raw["node"] and receipt["typescript"] == raw["typescript"]
    assert receipt["target"] == spec["target"] and receipt["text"] == spec["target"]["text"]
    assert receipt["positive"]["hit"] and not receipt["mutations"] and receipt["conditions"] == raw["conditions"] == sites

    prefix, events = raw["prefix"], raw["discoveries"]
    assert len(prefix) == N <= raw["runs"] and inputs.digest(prefix) == raw["digest"]
    assert 0 <= raw["ready"] <= raw["lastAt"] <= fast.BUDGET
    groups = [inputs.group("prefix", prefix), inputs.group("default100", prefix[:100])]
    groups.extend(inputs.group(str(e["index"]), [e["xs"]]) for e in events)
    inputs.confirm(job["term"], groups, receipt)
    for group, item in zip(groups, receipt["groups"]):
        assert not item["failures"] and not item["rejected"]
        xs = [event["xs"] for event in group["inputs"]]
        assert item["branches"] == sorted(paths.branches(job["term"], xs, sites))

    edges, first = set(), None
    index, stamp = 0, raw["ready"]
    for event, item in zip(events, receipt["groups"][2:]):
        assert index < event["index"] <= raw["runs"] and stamp <= event["at"] <= raw["lastAt"]
        index, stamp = event["index"], event["at"]
        assert item["branches"] == event["branches"] and bool(item["hits"]) == event["hit"]
        if index <= N:
            assert event["xs"] == prefix[index - 1]
        edges.update(item["branches"])
        if first is None and item["hits"]:
            first = stamp
    assert raw["branches"] == sorted(edges) and raw["targetAt"] == first
    batch, standard = receipt["groups"][:2]
    return dict(checked=True, strict=True, branches=sorted(edges), hit=first is not None, counts=dict(pbt=raw["runs"]),
                first=None if first is None else dict(phase="pbt", at=first), confirmedViolation=False,
                prefix=raw["digest"], prefixBranches=batch["branches"], prefixTarget=bool(batch["hits"]),
                standard100Branches=standard["branches"], standard100Target=bool(standard["hits"]))


def guided(work, campaign, destination, job, data, arm, hint, inputs, paths, sites, baseline):
    req = json.loads(data)
    if campaign:
        source = campaign / job["term"] / arm
        meta = inspect(source, arm, data)
        if meta.get("error") or meta.get("watchdog"):
            return dict(meta, checked=False, strict=False, error=meta.get("error") or "watchdog")
        # Translate process metadata for score_eight without modifying either campaign.
        # The new launcher does not collect concurrent-load samples.
        folder = inputs.root / "attempts" / arm / job["term"]
        process = read(source / "process.json")
        save(folder / "process.json", dict(process, flags=None, sha256=process["requestSha256"],
                                            label=job["label"], hintSha256=hint))
        for name in ("request.json", "campaign.json"):
            (folder / name).symlink_to(source / name)
    else:
        folder = work / job["label"]
        meta = inspect_artifact(req, read(folder / "campaign.json"), read(folder / "process.json"))

    # #785 includes timely crossing replays and treats skipped PBT duplicates separately.
    output = destination / arm if destination else None
    row = score(folder, job, req, inputs, paths, output, hint, sites, native=bool(destination))
    if not row["checked"]:
        return row
    if not meta["completePrefix"] or not row.get("hint") or row["counts"]["pbt"] != N:
        return dict(row, checked=False, strict=False, error="Requires all 160 inputs and active HINT")
    assert all(row[k] == baseline[k] for k in ("prefix", "prefixBranches", "prefixTarget")), "Prefix mismatch"
    row["confirmedViolation"] = False  # score() accepts only timely HOLDS outcomes.
    return row


def summary(rows, keys, arms, seed, denominators):
    result = {}
    for arm in arms:
        cases = {(t, seed): dict(P=rows[t]["P"], G=rows[t][arm]) for t in keys}
        result[arm] = dict(n=len(cases))
        for field, metrics in paired(cases, denominators).items():
            m = metrics["trials"]
            result[arm][field] = dict(P=m["p"], G=m["g"], denominator=m["denominator"], added=m["gained"],
                                      lost=m["lost"], shared=m["common"], wins=metrics["wins"],
                                      ties=metrics["ties"], losses=metrics["losses"])
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plain", type=Path)
    parser.add_argument("campaign", type=Path, nargs="?", help="Omit to verify the archived hybrid")
    parser.add_argument("--seed", type=int, default=602075376, help="Only used for the archived hybrid")
    parser.add_argument("--replay", type=Path, help="Fresh directory for independent Node receipts")
    args = parser.parse_args()
    plain = args.plain.resolve()
    work, saved, base = plain / "eight", plain / "fast", plain.parents[1]
    campaign = args.campaign.resolve() if args.campaign else None
    hint = read(plain / "build.json")["updated"]["usvm-ts-pbt.jar"]
    direct_plan = read(saved / "plan.json")
    node = direct_plan["node"]
    plan = read(campaign / "plan.json") if campaign else None
    if campaign and (plan["panel"] != "eight" or plan["hintSha256"] != hint):
        parser.error("Expected #785 eight-panel HINT")
    seed = plan["seed"] if campaign else args.seed
    arms = ARMS if campaign else ("frozen",)
    if args.replay:
        args.replay = args.replay.resolve()
        args.replay.mkdir(parents=True)
    scratch = args.replay or Path(gettempdir()).resolve()
    deps = base / "selector-audit" if args.replay else None
    rows, denominators = {}, {}
    with archive(base / "directions/real/usvm-real-classes-v2.zip") as z, tools(z, scratch, deps, node) as models:
        entries = list(fast.jobs(z, work))
        assert direct_plan["jobs"] == entries and direct_plan["driver"] == sha(fast.make_driver(z))
        controls = {j["term"]: j for j in entries if j["seed"] == seed}
        hybrids = {j["term"]: j for j in planned(z) if j["seed"] == seed and j["arm"] == "G"}
        terms = plan["terms"] if campaign else sorted(controls)
        jobs = dict(requests(plain, "eight", terms, seed))
        assert jobs and len(jobs) == len(terms)
        if campaign:
            assert plan["requestSha256"] == {t: sha(data) for t, data in jobs.items()}
        for term, data in jobs.items():
            job = hybrids[term]
            assert json.loads(data) == request_for(z, job, work, node)
            sites = json.loads(z.read(f"control/main/{term}.json"))["receipt"]["conditions"]
            universe = {f"{s['at']}-{i}" for s in sites for i in (0, 1)}
            denominators[term] = len(universe)
            assert len(universe) == 2 * len(sites)
            p = direct(saved, controls[term], *models, sites)
            assert set(p["branches"]) <= universe
            rows[term] = dict(P=p)
            for arm in arms:
                try:
                    row = guided(work, campaign, args.replay, job, data, arm, hint, *models, sites, p)
                    if row["checked"]:
                        assert set(row["branches"]) <= universe
                    rows[term][arm] = row
                except (AssertionError, ValueError, OSError, KeyError, TypeError, IndexError, struct.error,
                        subprocess.SubprocessError) as exc:
                    rows[term][arm] = dict(checked=False, strict=False, error=f"{type(exc).__name__}: {exc}")

    matched = [t for t, r in rows.items() if all(r[a]["checked"] for a in arms)]
    strict = [t for t in matched if all(rows[t][a]["strict"] for a in arms)]
    report = dict(seed=seed, control="archived direct Node fast-check 18 s", scheduled=len(terms),
                  replay="fresh Node" if args.replay else "preliminary path model only", denominators=denominators,
                  matched=summary(rows, matched, arms, seed, denominators),
                  strict=summary(rows, strict, arms, seed, denominators), rows=rows)
    print(json.dumps(report, indent=2, allow_nan=False))
    if len(matched) != len(terms):
        raise SystemExit(2)


if __name__ == "__main__":
    main()
