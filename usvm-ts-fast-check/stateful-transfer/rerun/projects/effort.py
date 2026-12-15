"""Post-hoc example counts and internal discovery timestamps, not a runtime benchmark.

N counts all captured prefix examples and all logged symbolic replay events,
including rejected events and repeats. It excludes symbolic exploration, solver
queries, skipped candidates, and work inside each replay. N is neither the
number of underlying executions nor an estimate of total computational cost.
"""
import argparse
from collections import Counter
import json
from pathlib import Path
from statistics import median

from compare import compare, consistent, supported
from launch import SEEDS, read
from stability import group_by_term, panel


BUDGETS = {"N": 1, "2N": 2}
ARMS = ("G", *BUDGETS)


def verify_events(base, trial):
    p, g = trial["P"], trial["G"]
    raw = read(base / p["label"] / "result.json")
    first = {}
    for event in raw["discoveries"]:
        for edge in event["branches"]:
            first.setdefault(edge, event["at"])
    assert first == p["firstTimes"]

    assert g["label"] == f"runs/{g['term']}/{g['seed']}/G"
    result = read(base / g["label"] / "campaign.json")["result"]
    prefix = result["concrete"]
    assert len(prefix["inputExport"]["records"]) == prefix["numRuns"] == g["prefixSize"] == 160
    assert result["pbtReceivedAtMillis"] == g["pbtMs"]
    assert all(g["firstTimes"][edge] == g["pbtMs"] for edge in g["prefixBranches"])
    inputs, goals = result.get("symbolicInputReplays", []), result.get("symbolicGoalReplays", [])
    assert len(inputs) == g["replayCount"] and len(goals) == g["goalReplayCount"]
    events = inputs + goals
    stamps = {e["nativeValidationFinishedAtMillis"] for e in events
              if e["completedWithinDeadline"] and e["replay"]["outcome"] == "HOLDS"}
    assert set(g["firstTimes"].values()) <= stamps | {g["pbtMs"]}
    assert all(0 <= t <= 18_000 for t in g["firstTimes"].values())

    return dict(prefix=g["prefixSize"], inputs=len(inputs), goals=len(goals),
                unknownReplays=sum(e["replay"]["outcome"] == "UNKNOWN" for e in events),
                reused=sum(bool(e.get("reusedConfirmation")) for e in events),
                skipped=int(g["skipped"]), loadFlagged=int(bool(g["loadFlags"])))


def observation(base, trial, row, *, cohort):
    p, g = trial["P"], trial["G"]
    assert (g["term"], g["seed"]) == (row["term"], row["seed"])
    counts = verify_events(base, trial)
    n = counts["prefix"] + counts["inputs"] + counts["goals"]
    edges, hits = row["branches"], row["hits"]
    required = edges["G"]
    assert required and required <= edges["P"]
    # Take the last first-discovery time over exactly the same set in each arm.
    # P uses the Node process clock. G receives the entire prefix at pbtMs and
    # records native replay completion on the separate JVM campaign clock.
    direct_ms = max(p["firstTimes"][edge] for edge in required)
    hybrid_ms = max(g["firstTimes"][edge] for edge in required)
    assert 0 <= direct_ms <= 18_000 and 0 <= hybrid_ms <= 18_000

    line = {k: row[k] for k in ("project", "term", "function", "seed", "denominator", "conditional")}
    line.update(cohort=cohort, **counts, N=n, pMatch=row["pMatch"], pMatchMs=direct_ms,
                gMatchMs=hybrid_ms, gPrefixMs=g["pbtMs"], G=len(required), P160=len(edges["P160"]),
                gTarget=hits["G"] if row["conditional"] else None)
    for arm, factor in BUDGETS.items():
        limit = factor * n
        assert limit <= p["count"]
        edges[arm] = {edge for edge, index in row["indices"].items() if index <= limit}
        hits[arm] = row["targetIndex"] is not None and row["targetIndex"] <= limit
        assert edges["P160"] <= edges[arm] <= edges["P"]
        line[f"P_{arm}"] = len(edges[arm])
        line[f"P_{arm}_target"] = hits[arm] if row["conditional"] else None
        line[f"G-P_{arm}_added"] = " ".join(sorted(required - edges[arm]))
        line[f"G-P_{arm}_missed"] = " ".join(sorted(edges[arm] - required))
    return line


def project_union(group):
    assert sorted(r["seed"] for r in group) == sorted(SEEDS)
    assert len({(r["project"], r["denominator"], r["conditional"]) for r in group}) == 1
    edges = {a: set.union(*(r["branches"][a] for r in group)) for a in ARMS}
    hits = {a: any(r["hits"][a] for r in group) for a in ARMS}
    return dict(term=group[0]["term"], conditional=group[0]["conditional"], denominator=group[0]["denominator"],
                branches=edges, hits=hits)


def summary(rows):
    conditional = [r for r in rows if r["conditional"]]
    arms = {a: dict(total=sum(len(r["branches"][a]) for r in rows),
                    targets=sum(r["hits"][a] for r in conditional)) for a in ARMS}
    return dict(n=len(rows), projects=len(group_by_term(rows)), denominator=sum(r["denominator"] for r in rows),
                targets=len(conditional), arms=arms, pairs={a: compare(rows, "G", a) for a in BUDGETS})


def times(lines):
    order = Counter()
    for line in lines:
        p, g = line["pMatchMs"], line["gMatchMs"]
        if p == g:
            order["same"] += 1
        else:
            order["pEarlier" if p < g else "gEarlier"] += 1
    return dict(n=len(lines), pEarlier=order["pEarlier"], gEarlier=order["gEarlier"], same=order["same"],
                medianPms=median(r["pMatchMs"] for r in lines), medianGms=median(r["gMatchMs"] for r in lines),
                medianPrefixMs=median(r["gPrefixMs"] for r in lines), loadFlagged=sum(r["loadFlagged"] for r in lines))


def analyze(bases):
    if not __debug__:
        raise ValueError("Run without -O")
    assert len(bases) == 2
    rows, lines = [], []
    for cohort, base in zip(("main", "extra"), bases):
        group, _ = panel(base)
        trials = [t for t in read(base / "trials.json") if supported(t)]
        assert len(trials) == len(group)
        for trial, row in zip(trials, group):
            lines.append(observation(base, trial, row, cohort=cohort))
            rows.append(row)

    grouped = group_by_term(rows)
    assert len(grouped) == len({r["project"].lower() for r in rows})
    unique = [project_union(group) for group in grouped.values()]
    conditional = [r for r in rows if r["conditional"]]
    consistency = {}
    for arm in BUDGETS:
        counts = consistent(rows, "G", arm)
        targets = consistent(conditional, "G", arm)
        for k in ("targetAdded", "targetLost"):
            counts[k] = targets[k]
        consistency[arm] = counts

    fields = ("prefix", "inputs", "goals", "unknownReplays", "reused", "skipped", "N")
    events = {key: sum(r[key] for r in lines) for key in fields}
    limits = [r["N"] for r in lines]
    events.update(minN=min(limits), medianN=median(limits), maxN=max(limits))
    wins = [r for r in lines if r["G"] > r["P160"]]
    return dict(events=events, main=summary(rows), pooled=summary(unique), consistency=consistency,
                timing=dict(all=times(lines), winsVsP160=times(wins)), rows=lines)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bases", nargs=2, type=Path, metavar="PANEL")
    print(json.dumps(analyze(parser.parse_args().bases), sort_keys=True, indent=2, allow_nan=False))
