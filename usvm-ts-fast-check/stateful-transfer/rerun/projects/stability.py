"""Seed stability and fast-check discovery indices in the two original #806 panels.

P is the 18 s control. A discovery index counts generated examples, including
duplicates. It does not measure the time or effort of the symbolic search.
"""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path

from compare import compare, consistent, outcomes, pooled, summarized, supported
from launch import SEEDS, read


BASELINES = ("P100", "P160", "P", "U", "S", "union")
THRESHOLDS = (10, 100, 160, 1_000, 10_000, 100_000, 1_000_000)
FAILURES = {"TIMEOUT", "ENGINE_FAILURE"}


def verify_direct(base, control, row):
    """Reconstruct first discoveries in the designated function, excluding helpers."""
    assert control["label"] == f"runs/{row['term']}/{row['seed']}/P"
    raw = read(base / control["label"] / "result.json")
    assert raw["seed"] == row["seed"] and raw["budget"] == 18_000
    assert raw["runs"] == control["count"] == row["pRuns"]
    assert raw["digest"] == control["prefix"]
    indices, target, last = {}, None, 0
    for event in raw["discoveries"]:
        index = event["index"]
        assert last < index <= raw["runs"] and 0 <= event["at"] <= raw["budget"]
        last = index
        if event["hit"] and target is None:
            target = index
        for edge in event["branches"]:
            indices.setdefault(edge, index)

    assert set(indices) == set(raw["branches"]) == set(control["branches"])
    assert target == row["targetIndex"] == control["targetIndex"]
    assert (target is not None) == row["hits"]["P"]
    found = {edge: indices[edge] for edge in row["branches"]["P"]}
    assert found == row["indices"]
    for n in (100, 160):
        assert {edge for edge, i in found.items() if i <= n} == row["branches"][f"P{n}"]
        assert (target is not None and target <= n) == row["hits"][f"P{n}"]

    hybrid = row["branches"]["G"]
    match = None
    if hybrid <= found.keys() and row["checkedG"]:
        match = max((found[edge] for edge in hybrid), default=0)
    assert match == row["pMatch"]
    return match is not None and {e for e, i in found.items() if i <= match} == hybrid


def panel(base):
    table = read(base / "results.json")
    trials = read(base / "trials.json")
    kept = [t for t in trials if supported(t)]
    assert len(trials) == table["sample"]["attempted"]
    assert len(kept) == len(table["rows"]) == len(trials) - table["sample"]["excluded"]
    rows = []
    for trial, saved in zip(kept, table["rows"]):
        term, seed = saved["term"], saved["seed"]
        case = table["cases"][term]
        sites = {site["at"] for site in case["sites"]}
        universe = {f"{at}-{bit}" for at in sites for bit in (0, 1)}
        assert len(universe) == saved["denominator"] > 0
        assert case["project"] == saved["project"]
        for arm, data in trial.items():
            assert (data["term"], data["project"], data["seed"]) == (term, saved["project"], seed)
            if arm in "USG":
                assert data["status"] == saved["arms"][arm]["status"]
        assert trial["G"]["hint"] == saved["hint"] == (trial["G"]["active"] == "HINT")
        assert trial["G"]["checked"] == saved["checkedG"]

        branches, hits = outcomes(trial, universe)
        assert saved["branches"] == {a: sorted(edges) for a, edges in branches.items()}
        assert saved["hits"] == hits
        row = dict(saved, branches=branches, function=case["name"])
        row["exactAtMatch"] = verify_direct(base, trial["P"], row)
        rows.append(row)

    assert summarized(rows) == table["main"]
    return rows, table["sample"]


def group_by_term(rows):
    groups = defaultdict(list)
    for r in rows:
        groups[r["term"]].append(r)
    return groups


def snapshot(rows):
    """Allow incomplete triples for trial totals, never for seed repeatability."""
    groups = group_by_term(rows)
    complete = [r for group in groups.values() if len(group) == len(SEEDS) for r in group]
    conditional = [r for r in complete if r["conditional"]]
    main = summarized(rows)
    unique = summarized(pooled(rows))
    comparisons = {}
    for arm in BASELINES:
        key = "G-" + arm
        counts = consistent(complete, "G", arm)
        target_counts = consistent(conditional, "G", arm)
        for field in ("targetAdded", "targetLost"):
            counts[field] = target_counts[field]
        comparisons[arm] = dict(trials=main["pairs"][key], pooled=unique["pairs"][key],
                                consistency=counts)
    return dict(main=main, pooled=unique, comparisons=comparisons, completeProjects=len(complete) // len(SEEDS),
                completeTargetProjects=len(conditional) // len(SEEDS))


def direct_counts(rows):
    values = sorted(r["pMatch"] for r in rows if r["pMatch"] is not None)
    quantiles = {}
    if values:
        for pct in (25, 50, 75, 90, 95, 99, 100):
            rank = (pct * len(values) + 99) // 100
            quantiles[f"p{pct}"] = values[rank - 1]
    reached = {}
    for limit in THRESHOLDS:
        available = [r for r in rows if r["pRuns"] >= limit]
        matched = sum(r["pMatch"] is not None and r["pMatch"] <= limit for r in available)
        reached[str(limit)] = dict(observed=len(available), matched=matched)
    return dict(n=len(rows), projects=len(group_by_term(rows)), matched=len(values),
                exactAtMatch=sum(r["exactAtMatch"] for r in rows), nearestRank=quantiles, byLimit=reached)


def by_u_status(rows):
    grouped = defaultdict(list)
    for r in rows:
        grouped[r["arms"]["U"]["status"]].append(r)
    result = {}
    for status, group in grouped.items():
        gain = compare(group, "G", "U")
        source = Counter()
        for r in group:
            b = r["branches"]
            extra = b["G"] - b["U"]
            source["prefixOnly"] += len(extra - b["symbolic"])
            source["symbolicOnly"] += len(extra - b["prefix"])
            source["both"] += len(extra & b["prefix"] & b["symbolic"])
        assert sum(source.values()) == gain["added"]
        result[status] = dict(n=len(group), projects=len(group_by_term(group)), **gain, **source)
    return result


def project_row(group):
    first = group[0]
    unique = pooled(group)
    row = {k: first[k] for k in ("cohort", "project", "term", "function", "kind", "conditional", "denominator")}
    row.update(seeds=len(group), hintSeeds=sum(r["hint"] for r in group),
               usableSeeds=sum(r["usable"] for r in group), pooledG=len(unique[0]["branches"]["G"]))
    for arm in BASELINES:
        trials = compare(group, "G", arm)
        combined = compare(unique, "G", arm)
        for key in ("larger", "smaller", "sameSet", "mixed", "added", "missed", "targetsAdded", "targetsLost"):
            row[f"G-{arm}_{key}"] = trials[key]
        for key in ("added", "missed", "targetsAdded", "targetsLost"):
            row[f"G-{arm}_pooled_{key}"] = combined[key]
    return row


def match_row(r):
    row = {k: r[k] for k in ("cohort", "project", "term", "function", "seed", "hint", "usable", "pRuns",
                             "pMatch", "exactAtMatch")}
    row["targetIndex"] = r["targetIndex"] if r["conditional"] else None
    for arm in ("G", "P100", "P160", "P"):
        row[arm] = len(r["branches"][arm])
    return row


def analyze(bases):
    if not __debug__:
        raise ValueError("Run without -O")
    assert len(bases) == 2
    rows, samples = [], {}
    for cohort, base in zip(("main", "extra"), bases):
        group, samples[cohort] = panel(base)
        for r in group:
            statuses = {arm["status"] for arm in r["arms"].values()}
            r.update(cohort=cohort, usable=statuses.isdisjoint(FAILURES))
            rows.append(r)

    groups = group_by_term(rows)
    assert len(groups) == len({r["project"].lower() for r in rows})
    for group in groups.values():
        assert sorted(r["seed"] for r in group) == sorted(SEEDS)
        assert len({(r["project"], r["conditional"], r["denominator"]) for r in group}) == 1
    usable = [r for r in rows if r["usable"]]
    full = [r for group in groups.values() if all(row["usable"] for row in group) for r in group]
    hint = [r for r in rows if r["hint"]]
    direct = {"all": direct_counts(rows)}
    for arm in ("P100", "P160"):
        wins = [r for r in rows if len(r["branches"]["G"]) > len(r["branches"][arm])]
        direct["winsVs" + arm] = direct_counts(wins)

    ordered = sorted(groups.values(), key=lambda g: g[0]["project"].lower())
    projects = [project_row(group) for group in ordered]
    matches = [match_row(r) for group in ordered for r in sorted(group, key=lambda r: SEEDS.index(r["seed"]))]
    return dict(**snapshot(rows), samples=samples, withoutFailures=snapshot(usable), fullTriples=snapshot(full),
                hintOnly=snapshot(hint), byUStatus=by_u_status(rows), direct=direct,
                projects=projects, matches=matches)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bases", nargs=2, type=Path, metavar="PANEL")
    print(json.dumps(analyze(parser.parse_args().bases), sort_keys=True, indent=2, allow_nan=False))
