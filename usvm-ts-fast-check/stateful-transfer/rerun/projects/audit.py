"""Replay observer groups once per trial, or recompute offline from immutable receipts."""
import argparse
from collections import defaultdict
import importlib.util
import json
from pathlib import Path

from admission import bind, digest, groups_for
from launch import SEEDS, candidates, controls, inspect, read, save, schedule, serialized, sha
from native import replay, spec_for


def verify_plan(base):
    jobs = defaultdict(dict)
    plans, roots, projects = [], set(), set()
    supplement = (base / "exclude.json").exists()
    waves = ("bodies",) if supplement else ("modules", "bodies")
    for wave in waves:
        plan = read(base / (wave + ".json"))
        assert plan["wave"] == wave and plan["seeds"] == SEEDS and plan["lanes"] == 2 and plan["batch"]
        plans.append({k: v for k, v in plan.items() if k not in ("wave", "jobs")})
        for name, expected in plan["pins"].items():
            assert sha((base / name).read_bytes()) == expected, name
        paths = candidates(base, wave)
        assert len(plan["jobs"]) == len(paths) * 12
        for path in paths:
            item = read(path)
            key = item["project"].lower()
            assert key not in projects and item["term"] == path.parent.name
            projects.add(key)
        for recorded, (job, data) in zip(plan["jobs"], schedule(base, paths, SEEDS)):
            request = read(base / job["label"] / "request.json")
            root_key = "root" if job["arm"] == "P" else "sourceRoot"
            root = Path(request[root_key])
            assert root.is_absolute() and root.parts[-3:] == ("subjects", job["term"], "source")
            roots.add(str(root.parents[2]))
            expected = dict(json.loads(data), **{root_key: str(root)})
            assert request == expected
            job["requestSha256"] = sha(serialized(expected))
            assert recorded == job, job["label"]
            assert (base / job["label"] / "request.json").read_bytes() == serialized(expected)
            jobs[job["term"], job["seed"]][job["arm"]] = recorded

    n = 22 if supplement else 105
    assert plans[0] == plans[-1] and len(roots) == 1 and len(jobs) == 3 * n and len(projects) == n
    if supplement:
        assert not projects.intersection(read(base / "exclude.json"))
    assert all(set(v) == set("PUSG") for v in jobs.values())
    for name, expected in read(base / "dependencies.json").items():
        assert sha((base / name).read_bytes()) == expected
    return jobs


def load_checks(base):
    spec = importlib.util.spec_from_file_location("campaign_checks", base / "campaign_checks.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def direct_groups(raw):
    def batch(name, values):
        return dict(name=name, inputs=[dict(xs=xs, outcome="HOLDS") for xs in values])

    groups = [batch("prefix", raw["prefix"]), batch("default100", raw["prefix"][:100])]
    groups.extend(batch(str(e["index"]), [e["xs"]]) for e in raw["discoveries"])
    return groups


def reference(base, item):
    ref = read(base / "preflight" / (item["term"] + ".json"))
    assert ref["target"] == item["target"] and ref["text"] == item["target"]["text"]
    assert ref["node"] == "v22.23.1" and ref["typescript"] == "5.9.2"
    assert ref["positive"]["hit"] and ref["positive"]["outcome"] == "HOLDS" and not ref["mutations"]
    pre, = ref["groups"]
    assert pre["name"] == "control" and pre["n"] == 1 + int(item["negative"] is not None)
    assert pre["hits"] == [1] and not pre["rejected"] and not pre["failures"]
    return ref


def receipt_for(base, adapter, item, seed, by_arm, *, repeat, receipts):
    groups = [dict(group, name=arm + "/" + group["name"]) for arm, inputs in by_arm.items() for group in inputs]
    expected_hash = sha(serialized(dict(case=item, groups=groups)))
    path = base / receipts / item["term"] / f"{seed}.json"
    if repeat or not path.exists():
        if adapter is None:
            raise ValueError(f"Native evidence missing at {path}")
        report = replay(base, adapter, item, groups)
        value = dict(inputsSha256=expected_hash, report=report)
        if path.exists():
            assert read(path) == value, path
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            save(path, value)
    saved = read(path)
    assert saved["inputsSha256"] == expected_hash
    ref = reference(base, item)
    report = saved["report"]
    assert dict(report, groups=ref["groups"]) == ref
    assert len(groups) == len(report["groups"])
    result = {arm: dict(report, groups=[]) for arm in by_arm}
    for group, record in zip(groups, report["groups"]):
        assert group["name"] == record["name"] and len(group["inputs"]) == record["n"]
        arm, name = record["name"].split("/", 1)
        result[arm]["groups"].append(dict(record, name=name))
    return result


def trial(base, adapter, checks, jobs, *, repeat=False, receipts="receipts"):
    term, seed = jobs["P"]["term"], jobs["P"]["seed"]
    item = read(base / "subjects" / term / "case.json")
    sites = reference(base, item)["conditions"]
    universe = {f"{c['at']}-{v}" for c in sites for v in (0, 1)}
    assert len(universe) == 2 * len(sites) > 0
    rows, by_arm = {}, {}
    for arm in "PUSG":
        job = jobs[arm]
        folder = base / job["label"]
        inspect(base, job)
        req, proc = read(folder / "request.json"), read(folder / "process.json")
        row = rows[arm] = dict(job, exit=proc["exit"], watchdog=proc["watchdog"], wallMs=proc["wallMs"],
                              loadSamples=proc.get("samples"), loadFlags=proc.get("flags"), error=None,
                              denominator=len(universe), checked=False, strict=False, branches=[], hit=False,
                              prefixSize=0, prefixBranches=[], prefixTarget=False, symbolicBranches=[], symbolicTarget=False)
        if arm == "P":
            # A failed baseline cannot serve as a comparator.
            assert proc["exit"] == 0 and not proc["watchdog"], job["label"]
            raw = read(folder / "result.json")
            process = dict(proc, request=proc["requestSha256"], result=proc["resultSha256"])
            by_arm[arm] = direct_groups(raw)
            continue

        assert proc["batch"] == "1"
        if not proc.get("campaignSha256"):
            assert not (folder / "campaign.json").exists()
            row.update(error="No campaign artifact", status="MISSING", stop="MISSING", hint=False)
            by_arm[arm] = []
            continue
        artifact = read(folder / "campaign.json")
        by_arm[arm] = groups_for(checks, row, req, artifact)
        n = row["prefixSize"]
        assert row["prefix"] == digest(raw["prefix"][:n]), job["label"]

    reports = receipt_for(base, adapter, item, seed, by_arm, repeat=repeat, receipts=receipts)
    control = rows["P"]
    spec = spec_for(base, item)
    evidence = dict(control, pins=item["pins"], domains=spec["domains"], process=process, result=raw, receipt=reports["P"])
    control.update(controls.score(evidence), prefixSize=160, distinctPrefix=len({tuple(xs) for xs in raw["prefix"]}),
                   elapsedMs=raw["finish"])
    for arm in "USG":
        row = rows[arm]
        if row["error"]:
            continue
        bind(row, by_arm[arm], reports[arm]["groups"], universe)
        if row["prefixSize"] == 160:
            for field in ("prefix", "prefixBranches", "prefixTarget"):
                assert row[field] == control[field], (row["label"], field)
            assert reports[arm]["groups"][0]["hits"] == reports["P"]["groups"][0]["hits"]

    return rows


def evaluate(base, adapter=None, *, partial=False, repeat=False):
    if not __debug__:
        raise ValueError("Run without -O")
    jobs = verify_plan(base)
    checks = load_checks(base)
    trials = []
    for (term, seed), jobs_for_seed in jobs.items():
        ready = all((base / j["label"] / "process.json").is_file() for j in jobs_for_seed.values())
        if not ready and partial:
            continue
        assert ready, (term, seed)
        try:
            result = trial(base, adapter, checks, jobs_for_seed, repeat=repeat)
        except Exception:
            print(f"Failed to verify {term} seed {seed}", flush=True)
            raise
        trials.append(result)
    return trials


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("--adapter", type=Path)
    parser.add_argument("--partial", action="store_true")
    parser.add_argument("--repeat", action="store_true")
    args = parser.parse_args()
    assert not args.repeat or args.adapter is not None
    base = args.base.resolve()
    trials = evaluate(base, args.adapter, partial=args.partial, repeat=args.repeat)
    data = serialized(trials)
    path = base / ("interim.json" if args.partial else "trials.json")
    if args.partial or not path.exists():
        path.write_bytes(data)
    else:
        assert path.read_bytes() == data

    print("Trials verified", len(trials), sha(data))
    for arm in "PUSG":
        rows = [t[arm] for t in trials]
        print(arm, "verified", sum(r["checked"] for r in rows), "strict", sum(r["strict"] for r in rows),
              "outcomes", sum(len(r["branches"]) for r in rows), "targets", sum(r["hit"] for r in rows))


if __name__ == "__main__":
    main()
