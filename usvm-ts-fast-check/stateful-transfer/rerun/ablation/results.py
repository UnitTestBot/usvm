"""Compare paired, replay-confirmed coverage over a common 18-second horizon."""
import argparse
from collections import Counter, defaultdict
import csv
import io
import json
from pathlib import Path
from statistics import mean, median

from observations import ARMS, BUDGET, load

CUTOFFS = (1000, 2000, 3000, 5000, 7500, 10000, 12000, 15000, BUDGET)
SCHEDULE = {"ten": ("PG", "PU", "US", "SG", "UG"), "eight": ("PG", "PU", "US", "SF", "FG", "SG", "UG")}


def summary(samples):
    values = list(samples)
    if not values:
        return dict(n=0)
    return dict(n=len(values), total=sum(values), mean=mean(values), median=median(values),
                low=min(values), high=max(values))


def paired(items):
    """All differences are reference minus candidate. Positive means earlier or less work."""
    pairs = [(t, x, y) for t, x, y in items if x is not None and y is not None]
    if not pairs:
        return dict(n=0)
    savings, relative = [], []
    by_term = defaultdict(list)
    for term, x, y in pairs:
        diff = x - y
        savings.append(diff)
        if x > 0:
            relative.append(100 * diff / x)
        by_term[term].append(diff)
    return dict(n=len(pairs), before=median(x for _, x, _ in pairs), after=median(y for _, _, y in pairs),
                totalBefore=sum(x for _, x, _ in pairs), totalAfter=sum(y for _, _, y in pairs),
                medianSaving=median(savings), meanSaving=mean(savings),
                medianPercentSaved=median(relative) if relative else None,
                wins=sum(d > 0 for d in savings), losses=sum(d < 0 for d in savings), ties=savings.count(0),
                programsFaster=sum(median(v) > 0 for v in by_term.values()), programs=len(by_term))


def edges(case, arm):
    if arm == "100":
        return set(case["P"]["standard100Branches"])
    if arm == "160":
        return set(case["P"]["prefixBranches"])
    if arm == "union":
        return edges(case, "U") | edges(case, "160")
    return set(case[arm]["branches"])


def target(case, arm):
    if arm == "100":
        return case["P"]["standard100Target"]
    if arm == "160":
        return case["P"]["prefixTarget"]
    if arm == "union":
        return target(case, "U") or target(case, "160")
    return case[arm]["hit"]


def term(case):
    return case["P"]["term"]


def pooled(cases, arm):
    return {(term(case), e) for case in cases for e in edges(case, arm)}


def coverage(cases, arm):
    den = {term(c): c["P"]["denominator"] for c in cases}
    hits = [term(c) for c in cases if target(c, arm)]
    unique = len(pooled(cases, arm))
    return dict(n=len(cases), terms=len(den), unique=unique, denominator=sum(den.values()),
                pct=100 * unique / sum(den.values()) if den else None, targets=len(set(hits)), hits=len(hits),
                observations=sum(len(edges(c, arm)) for c in cases), possible=sum(den[term(c)] for c in cases))


def changes(cases, reference, candidate):
    gains, losses, hits, misses, deltas = [], [], [], [], []
    for case in cases:
        index = [term(case), case["P"]["seed"]]
        old, new = edges(case, reference), edges(case, candidate)
        gains.extend(index + [edge] for edge in sorted(new - old))
        losses.extend(index + [edge] for edge in sorted(old - new))
        deltas.append(len(new) - len(old))
        old_hit, new_hit = target(case, reference), target(case, candidate)
        if new_hit and not old_hit:
            hits.append(index)
        if old_hit and not new_hit:
            misses.append(index)
    before, after = pooled(cases, reference), pooled(cases, candidate)
    return dict(n=len(cases), added=gains, lost=losses, newHits=hits, lostHits=misses,
                pooledAdded=sorted(map(list, after - before)), pooledLost=sorted(map(list, before - after)),
                wins=sum(d > 0 for d in deltas), ties=deltas.count(0), losses=sum(d < 0 for d in deltas))


def delay(row, conservative):
    if not conservative or row["arm"] == "P":
        return 0
    return max(0, row["wallMs"] - row["elapsedMs"])


def clock_ok(row):
    return row["arm"] == "P" or abs(row["clockGapMs"]) < 1000


def timely(row, conservative=False):
    offset = delay(row, conservative)
    return {edge: t + offset for edge, t in row["firstTimes"].items() if t + offset <= BUDGET}


def goal(row, conservative=False):
    if row["targetMs"] is None:
        return None
    at = row["targetMs"] + delay(row, conservative)
    return at if at <= BUDGET else None


def area(times):
    return sum(BUDGET - t for t in times.values()) / BUDGET


def curve(rows, conservative=False):
    den = sum(r["denominator"] for r in rows)
    series = [timely(r, conservative) for r in rows]
    goals = [goal(r, conservative) for r in rows]
    mass = sum(area(s) for s in series)
    if not den:
        return dict(n=0)
    return dict(n=len(rows), possible=den, aucPct=100 * mass / den,
                aucMacroPct=mean(100 * area(s) / r["denominator"] for s, r in zip(series, rows)),
                targetWaitMs=mean(t if t is not None else BUDGET for t in goals),
                targetHits=sum(t is not None for t in goals),
                at={str(t): dict(outcomes=sum(x <= t for s in series for x in s.values()),
                                 targets=sum(x is not None and x <= t for x in goals)) for t in CUTOFFS})


def statistics(cases, arm):
    rows = [case[arm] for case in cases]
    available = [row for row in rows if row["checked"] and clock_ok(row)]
    data = dict(n=len(rows), normal=curve(available), conservative=curve(available, conservative=True),
                checked=sum(r["checked"] for r in rows), strict=sum(r["strict"] for r in rows),
                confirmed=sum(r["confirmedViolation"] for r in rows),
                targetMs=summary(r["targetMs"] for r in available if r["hit"]),
                wallMs=summary(r["wallMs"] for r in available))
    if arm == "P":
        data["calls"] = sum(r["count"] for r in rows)
        return data

    for field in ("status", "stop", "confirmation", "active", "exit", "error"):
        data[field] = dict(Counter(str(row.get(field)) for row in rows))
    for field in ("checks", "unknown", "solveMs", "completed", "replays", "crossings", "skipped", "pbtMs",
                  "unresolved", "elapsedMs", "targetRank", "reroutes", "late", "excludedCrossing",
                  "initialCovered", "initialGoals", "statementGoals", "symbolicBudget"):
        data[field] = summary(r[field] for r in rows if r.get(field) is not None)
    for field in ("omissions", "counts", "replayStatus"):
        data[field] = dict(sum((Counter(r.get(field, {})) for r in rows), Counter()))
    data.update(flags=sum(bool(r["flags"]) for r in rows), missingLoad=sum(bool(r["loadUnavailable"]) for r in rows),
                clockIssues=sum(not clock_ok(r) for r in rows), watchdogs=sum(r["watchdog"] for r in rows),
                hints=sum(r["hint"] for r in rows), fullPrefix=sum(r["prefix"] is not None for r in rows),
                overBudget=sum(r["wallMs"] > BUDGET for r in rows),
                newAfterPrefix=sum(len(set(r["symbolicBranches"]) - set(r["prefixBranches"])) for r in rows),
                redundant=sum(len(set(r["symbolicBranches"]) & set(r["prefixBranches"])) for r in rows))
    return data


def aligned(cases, contrast):
    a, b = contrast
    return [c for c in cases if all(c[k]["checked"] and clock_ok(c[k]) for k in (a, b))]


def full_match(case):
    prefix = case["P"]["prefix"]
    return (all(row["checked"] for row in case.values())
            and all(row["prefix"] == prefix for arm, row in case.items() if arm != "U")
            and all(row["hint"] for arm, row in case.items() if arm in ("F", "G")))


def simple_times(cases, contrast):
    a, b = contrast
    return {k: paired((term(c), c[a].get(k), c[b].get(k)) for c in cases)
            for k in ("wallMs", "targetMs", "elapsedMs", "checks", "completed", "replays")}


def time_comparison(cases, contrast):
    a, b = contrast
    valid = aligned(cases, contrast)
    direct = a == "P"
    result = dict(n=len(valid))
    for label, subset in (("all", valid), ("strict", [c for c in valid if c[a]["strict"] and c[b]["strict"]]),
                          ("prefixReached", [c for c in valid if target(c, "160")]),
                          ("remaining", [c for c in valid if not target(c, "160")])):
        data = simple_times(subset, contrast)
        data["conservativeTargetMs"] = paired((term(c), goal(c[a], True), goal(c[b], True)) for c in subset)
        data["cappedWaitMs"] = paired((term(c), BUDGET if not c[a]["hit"] else c[a]["targetMs"],
                                       BUDGET if not c[b]["hit"] else c[b]["targetMs"]) for c in subset)
        data["aucGainPp"] = summary(100 * (area(c[b]["firstTimes"]) - area(c[a]["firstTimes"])) /
                                    c["P"]["denominator"] for c in subset)
        if direct:
            # A fixed-duration control runs to expiry even after its last new edge.
            data.pop("wallMs")
        else:
            data["targetRank"] = paired((term(c), c[a].get("targetRank"), c[b].get("targetRank")) for c in subset)
            symbolic = [c for c in subset if c[a]["symbolicTarget"] and c[b]["symbolicTarget"]]
            data["symbolicAfterPrefixMs"] = paired(
                (term(c), c[a]["symbolicTargetMs"] - (c[a]["pbtMs"] or 0),
                 c[b]["symbolicTargetMs"] - (c[b]["pbtMs"] or 0)) for c in symbolic
            )
            data["symbolicHits"] = {k: sum(c[k]["symbolicTarget"] for c in subset) for k in contrast}
        result[label] = data

    if not direct:
        both_clear = [c for c in valid if all(c[x]["flags"] == c[x]["loadUnavailable"] == 0 for x in (a, b))]
        result["noLoadFlags"] = simple_times(both_clear, contrast)
        for first in (a, b):
            earlier = [c for c in valid if c[first]["position"] == min(c[a]["position"], c[b]["position"])]
            result["first" + first] = simple_times(earlier, contrast)
    omissions = {}
    for name in sorted({term(c) for c in valid}):
        rest = [c for c in valid if term(c) != name]
        times = simple_times(rest, contrast)
        omissions[name] = dict(targetMs=times["targetMs"].get("medianSaving"),
                               wallMs=None if direct else times["wallMs"].get("medianSaving"),
                               uniqueChange=len(pooled(rest, b)) - len(pooled(rest, a)),
                               hitChange=sum(target(c, b) - target(c, a) for c in rest))
    result["omitOneProgram"] = omissions
    return result


def threshold(stamps, size, *, pct):
    n = (pct * size + 99) // 100
    return stamps[n - 1] if n and len(stamps) >= n else None


def progress(cases, arms, *, conservative):
    """Time to the first outcome the common prefix missed, and to the observed union."""
    times = {arm: {} for arm in arms}
    for case in cases:
        prefix = edges(case, "160")
        observed = set().union(*(edges(case, arm) for arm in arms))
        for arm in arms:
            first = timely(case[arm], conservative)
            outside = [t for k, t in first.items() if k not in prefix]
            stamps = sorted(first.values())
            times[arm][term(case), case["P"]["seed"]] = {
                "extra": min(outside, default=None),
                "all": threshold(stamps, len(observed), pct=100),
                "half": threshold(stamps, len(observed), pct=50),
                "threeQuarters": threshold(stamps, len(observed), pct=75),
            }
    answer = {}
    for metric in ("extra", "all", "half", "threeQuarters"):
        by_arm, paired_times = {}, {}
        for arm in arms:
            seq = {key: m[metric] for key, m in times[arm].items()}
            by_arm[arm] = dict(success=summary(t for t in seq.values() if t is not None),
                               wait=summary(BUDGET if t is None else t for t in seq.values()))
            for candidate in arms[arms.index(arm) + 1:]:
                paired_times[arm + candidate] = paired(
                    (k[0], v, times[candidate][k][metric]) for k, v in seq.items()
                )
        answer[metric] = dict(arms=by_arm, paired=paired_times)
    return answer


def panel_results(cases, panel):
    arms = "P" + ARMS[panel]
    matched = [c for c in cases if full_match(c)]
    strict = [c for c in matched if all(r["strict"] for r in c.values())]
    timed = [c for c in matched if all(clock_ok(r) for r in c.values())]
    results = dict(n=len(cases), runs={arm: statistics(cases, arm) for arm in arms},
                   times={pair: time_comparison(cases, pair) for pair in SCHEDULE[panel]},
                   progress=progress(timed, arms, conservative=False),
                   conservativeProgress=progress(timed, arms, conservative=True))
    methods = ["100", "160", *arms, "union"]
    contrasts = [(a, b) for a, b in SCHEDULE[panel]] + [("160", "U"), ("160", "G"), ("union", "G"), ("union", "S")]
    for name, subset in (("all", cases), ("matched", matched), ("strict", strict)):
        results[name] = dict(coverage={method: coverage(subset, method) for method in methods},
                             comparisons={a + b: changes(subset, a, b) for a, b in contrasts})
    return results


def table_row(case):
    head = case["P"]
    line = {k: head[k] for k in ("panel", "term", "seed", "denominator")}
    line.update(prefix=head["prefix"], p100=len(edges(case, "100")), p160=len(edges(case, "160")),
                prefixHit=target(case, "160"), union=len(edges(case, "union")), directCalls=head["count"])
    for a, b in (("P", "G"), ("U", "G"), ("160", "G"), ("union", "G")):
        line[a + b + "_added"] = len(edges(case, b) - edges(case, a))
        line[a + b + "_lost"] = len(edges(case, a) - edges(case, b))
    for arm in "PUSFG":
        r = case.get(arm, {})
        line[arm + "_branches"] = len(r["branches"]) if r.get("checked") else None
        for k in ("hit", "targetMs", "targetRank", "wallMs", "pbtMs", "elapsedMs", "status", "confirmation",
                  "checks", "completed", "replays", "crossings", "skipped", "strict", "checked", "error",
                  "flags", "samples", "clockGapMs", "position"):
            line[arm + "_" + k] = r.get(k)
        line[arm + "_targetInput"] = json.dumps(r["targetInput"]) if r.get("targetInput") else None
    return line


def render(base, cases, *, write):
    panels = {name: panel_results([c for c in cases if c["P"]["panel"] == name], name) for name in ARMS}
    payloads = {}
    for name, data in (("results", panels), ("cases", cases)):
        payloads[name + ".json"] = json.dumps(data, sort_keys=True, indent=2, allow_nan=False) + "\n"
    stream = io.StringIO()
    writer = csv.DictWriter(stream, fieldnames=table_row(cases[0]).keys(), lineterminator="\n")
    writer.writeheader()
    writer.writerows(map(table_row, cases))
    payloads["pairs.csv"] = stream.getvalue()
    for name, data in payloads.items():
        path = base / name
        if write:
            path.write_text(data, encoding="utf-8")
        else:
            assert path.read_bytes() == data.encode(), path
    return panels


def main():
    if not __debug__:
        raise ValueError("Run without -O")
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("base", type=Path)
    ap.add_argument("--write", action="store_true")
    args = ap.parse_args()
    cases = list(load(args.base))
    panels = render(args.base, cases, write=args.write)
    for name, panel in panels.items():
        print(name, panel["all"]["coverage"])
        for pair, data in panel["times"].items():
            print(pair, "target", data["all"]["targetMs"], "process", data["all"].get("wallMs"))


if __name__ == "__main__":
    main()
