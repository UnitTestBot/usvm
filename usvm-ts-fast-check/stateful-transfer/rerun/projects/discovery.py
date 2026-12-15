"""Exact first-discovery curves for direct fast-check versus the frozen G result."""
from collections import Counter

from compare import representative_terms
from launch import read
import stability


def observations(bases):
    rows = []
    for cohort, base in zip(("main", "extra"), bases):
        group, _ = stability.panel(base)
        terms = {r["term"] for r in group}
        selected = representative_terms(read(base / "families.json"), terms, "reviewed")
        for row in group:
            # Additional cross-panel sensitivity: the two RGB-to-HSL routines have different syntax.
            representative = row["term"] in selected and row["term"] != "fn-samuelmtimbo-unit"
            selectors = {s["status"] for s in row["arms"].values()}
            g = row["branches"]["G"]
            assert g <= row["indices"].keys()
            assert row["hits"]["G"] and row["hits"]["P"]
            rows.append(dict(cohort=cohort, project=row["project"], function=row["function"], seed=row["seed"],
                             denominator=row["denominator"], directRuns=row["pRuns"], hint=row["hint"],
                             usable=selectors.isdisjoint(stability.FAILURES), representative=representative,
                             common=sorted(row["indices"][e] for e in g),
                             directOnly=sorted(i for e,i in row["indices"].items() if e not in g),
                             target=row["targetIndex"] if row["conditional"] else None))
    return rows


def point(rows, n):
    p = g = gained = missed = wins = losses = hits = 0
    for r in rows:
        assert r["directRuns"] >= n
        extra = sum(i <= n for i in r["directOnly"])
        missing = sum(i > n for i in r["common"])
        wins += int(missing > extra)
        losses += int(extra > missing)
        g += len(r["common"])
        p += len(r["common"]) + extra - missing
        gained += missing
        missed += extra
        hits += int(r["target"] is not None and r["target"] <= n)
    return dict(inputs=n, P=p, G=g, gained=gained, missed=missed, wins=wins, losses=losses, targets=hits)


def series(rows):
    direct = sorted(i for r in rows for i in r["common"] + r["directOnly"])
    hits = sorted(r["target"] for r in rows if r["target"] is not None)
    captured = sum(len(r["common"]) for r in rows)
    enough = direct[captured - 1]
    complete = max(i for r in rows for i in r["common"])
    maximum = min(r["directRuns"] for r in rows)
    assert maximum >= max(direct[-1], hits[-1])
    support = sorted({1, 100, 160, 320, 1_000, 10_000, 100_000, 1_000_000, maximum, *direct, *hits})
    curve = [point(rows, n) for n in support]
    assert next(p["inputs"] for p in curve if p["P"] >= p["G"]) == enough
    assert next(p["inputs"] for p in curve if not p["gained"]) == complete
    assert next(p["inputs"] for p in curve if p["targets"] == len(hits)) == hits[-1]
    additions = Counter()
    for row in rows:
        additions[row["project"]] += sum(i > 160 for i in row["common"])
    return dict(n=len(rows), projects=len({r["project"] for r in rows}), maximum=maximum,
                denominator=sum(r["denominator"] for r in rows), targets=len(hits),
                matchCount=enough, fullSet=complete, allTargets=hits[-1], curve=curve,
                topContributors=dict(additions.most_common(5)))


def analyze(bases):
    rows = observations(bases)
    selected = dict(all=rows)
    for cohort in ("main", "extra"):
        selected[cohort] = [r for r in rows if r["cohort"] == cohort]
    for key in ("hint", "usable", "representative"):
        selected[key] = [r for r in rows if r[key]]
    series_by_scope = {k:series(group) for k,group in selected.items()}
    return dict(scopes=series_by_scope, observations=rows)
