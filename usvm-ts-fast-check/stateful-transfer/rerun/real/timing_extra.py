"""Compare fixed cohorts. Time to the last added outcome requires equal final sets."""
from collections import Counter
import csv
from statistics import median

from frozen import PANELS, save

BUDGET = 18_000
ARMS = "PSGH"
HYBRIDS = "SGH"
CONTRASTS = ("GS", "HS", "GH")


def table(file, rows, fields):
    with file.open("x", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=fields, lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def in_budget(stamp):
    return type(stamp) is int and 0 <= stamp <= BUDGET


def stamp_run(row, ref):
    batch = row.get("pbtMs")
    elapsed, wall = row.get("elapsedMs"), row.get("wallMs")
    row["batchInBudget"] = in_budget(batch)
    row["elapsedInBudget"] = in_budget(elapsed)
    row["wallInBudget"] = in_budget(wall)
    row["verifiedInBudget"] = False
    row["comparable"] = False
    if not row["eligible"]:
        return {}

    assert row["digest"] == ref["digest"]
    initial = set(ref["PBT160"]["branches"])
    final = set(row["branches"])
    assert initial <= final
    admitted = in_budget(batch) and type(elapsed) is int and batch <= elapsed
    times = {}
    if row["arm"] != "P":
        observed = initial.copy()
        previous = batch
        for rank, event in enumerate(row["events"], start=1):
            at = event["at"]
            if not (admitted and previous <= at <= elapsed and in_budget(at)):
                admitted = False
                break
            additions = set(event["branches"]) - observed
            assert additions == set(event["added"])
            for edge in additions:
                times[edge] = (at, rank)
            observed.update(additions)
            previous = at
        if admitted:
            assert observed == final
    row["verifiedInBudget"] = admitted
    # G can deliberately skip candidates identical to known PBT inputs.
    missing = dict(row["omissions"])
    missing["symbolicUncheckedInputs"] = max(0, missing["symbolicUncheckedInputs"] - row.get("skipped", 0))
    row["unexplainedOmissions"] = sum(missing.values())
    row["comparable"] = bool(admitted and row["strict"] and not row["late"] and not any(missing.values()))
    return times if admitted else {}


def delta(rows, a, b, field):
    values = [r[a + field] - r[b + field] for r in rows
              if r[a + field] is not None and r[b + field] is not None]
    return dict(n=len(values), earlier=sum(t < 0 for t in values), equal=values.count(0),
                later=sum(t > 0 for t in values), median_ms=median(values) if values else None)


def comparison(pairs, events, a, b):
    valid = [p for p in pairs if p["sameSets"]]
    valid_events = [e for e in events if e["sameSets"]]
    quiet = [p for p in valid if p[a+"_quiet"] and p[b+"_quiet"]]
    others = [p for p in valid if p["client"] != "loiane-cancel"]
    return dict(first=delta(valid, a, b, "_first_ms"), last=delta(valid, a, b, "_last_ms"),
                quietCases=len(quiet), quietLast=delta(quiet, a, b, "_last_ms"),
                excludingLoianeLast=delta(others, a, b, "_last_ms"),
                perOutcome=delta(valid_events, a, b, "_ms"),
                afterBatch=delta(valid_events, a, b, "_after_batch_ms"),
                rank=delta(valid_events, a, b, "_rank"))


def summarize(out, rows, references, panel):
    cohort = [r for r in rows if r["panel"] == panel]
    by_key = {(r["term"], r["seed"], r["arm"]): r for r in cohort}
    assert len(cohort) == len(by_key) == PANELS[panel] * len(ARMS)
    pairs, events, differences = [], [], []
    fixed = ("PBT160", "PBT10000")
    totals = {arm: [] for arm in (*fixed, *ARMS)}
    for (case_panel, term, seed), ref in sorted(references.items()):
        if case_panel != panel:
            continue
        arms = {a: by_key[term, seed, a] for a in ARMS}
        times = {a: stamp_run(row, ref) for a, row in arms.items()}
        sets = {a: set(row["branches"]) for a, row in arms.items() if row["verifiedInBudget"]}
        for key in fixed:
            sets[key] = set(ref[key]["branches"])
        for key, values in sets.items():
            totals[key].append((term, values))

        eligible = all(arms[a]["comparable"] for a in HYBRIDS)
        observed_same = None
        if all(a in sets for a in HYBRIDS):
            observed_same = sets["S"] == sets["G"] == sets["H"]
        same = eligible and observed_same
        all_arms = eligible and arms["P"]["comparable"]
        pair = dict(client=term, seed=seed, prefix=len(sets["PBT160"]), pbt10000=len(sets["PBT10000"]),
                    observedSameSets=observed_same, hybridsComparable=eligible, sameSets=same, allComparable=all_arms)
        for a, row in arms.items():
            pair[a] = len(sets[a]) if a in sets else None
            pair[a + "_flags"] = row.get("flags")
            pair[a + "_quiet"] = row.get("flags") == 0 and row.get("loadUnavailable") == 0
            pair[a + "_batch_ms"] = row.get("pbtMs")
            pair[a + "_pbt"] = row.get("pbt")
            pair[a + "_in_budget"] = row["verifiedInBudget"]
            pair[a + "_complete"] = row["comparable"]
            if a != "P":
                stamps = [t for t, rank in times[a].values()]
                pair[a + "_checks"] = row.get("checks")
                pair[a + "_first_ms"] = min(stamps, default=None)
                pair[a + "_last_ms"] = max(stamps, default=None)
        diff = dict(client=term, seed=seed, observedSameSets=observed_same, sameSets=same,
                    edges={a: sorted(x) for a, x in sets.items()})
        for a, b in ("GP", "SP", "HP", *CONTRASTS):
            known = a in sets and b in sets
            pair[f"{a}_only_vs_{b}"] = len(sets[a] - sets[b]) if known else None
            pair[f"{b}_only_vs_{a}"] = len(sets[b] - sets[a]) if known else None
        pairs.append(pair)
        differences.append(diff)

        for edge in sorted(set().union(*(set(times[a]) for a in HYBRIDS))):
            item = dict(client=term, seed=seed, outcome=edge, sameSets=same,
                        also_P=int(edge in sets["P"]) if "P" in sets else None)
            for arm in HYBRIDS:
                stamp, rank = times[arm].get(edge, (None, None))
                item[arm + "_ms"] = stamp
                item[arm + "_after_batch_ms"] = stamp - arms[arm]["pbtMs"] if stamp is not None else None
                item[arm + "_rank"] = rank
            events.append(item)

    assert len(pairs) == PANELS[panel]
    table(out / f"{panel}-pairs.csv", pairs, list(pairs[0]))
    fields = ["client", "seed", "outcome", "sameSets", "also_P"]
    fields.extend(a + suffix for a in HYBRIDS for suffix in ("_ms", "_after_batch_ms", "_rank"))
    table(out / f"{panel}-events.csv", events, fields)
    save(out / f"{panel}-sets.json", differences)
    coverage = {key: dict(n=len(group), summed=sum(len(s) for _, s in group),
                          pooled=len({(term, edge) for term, s in group for edge in s}))
                for key, group in totals.items()}
    audit, wins = {}, {}
    for a in ARMS:
        selected = [row for row in cohort if row["arm"] == a]
        audit[a] = dict(stops=Counter(r.get("stop") or "missing" for r in selected),
                        errors=sum("error" in r for r in selected), flags=sum(bool(r.get("flags")) for r in selected),
                        **{key: sum(bool(r[key]) for r in selected) for key in
                           ("batchInBudget", "verifiedInBudget", "elapsedInBudget", "wallInBudget", "comparable")})
        if a != "P":
            comparable = [p for p in pairs if p["allComparable"]]
            added, lost = f"{a}_only_vs_P", f"P_only_vs_{a}"
            wins[a] = dict(n=len(comparable), added=sum(p[added] for p in comparable),
                           lost=sum(p[lost] for p in comparable),
                           strictWins=sum(p[added] > 0 and p[lost] == 0 for p in comparable))

    timeline = {t: {a: sum(e["sameSets"] and e[a+"_ms"] <= t for e in events) for a in HYBRIDS}
                for t in range(6000, 11000, 1000)}
    return dict(cases=len(pairs), hybridsComparable=sum(p["hybridsComparable"] for p in pairs),
                differentSets=sum(p["observedSameSets"] is False for p in pairs),
                missingSets=sum(p["observedSameSets"] is None for p in pairs),
                sameSets=sum(p["sameSets"] for p in pairs), allComparable=sum(p["allComparable"] for p in pairs),
                addedOutcomes=sum(e["sameSets"] for e in events), coverage=coverage, audit=audit, vsP=wins,
                timing={a+"-"+b: comparison(pairs, events, a, b) for a, b in CONTRASTS}, timeline=timeline)
