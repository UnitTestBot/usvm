"""Paired HINT minus MIX delays. Retain every failed, late and censored trial."""
import json
from statistics import median

from report import save
from run import read, require


ARMS = ("MIX", "HINT")
METRICS = ("batch", "first_new", "t100", "patterns_all", "first_false", "official", "wall")


def trial(row, budget):
    first = {}
    patterns = {}
    entries = sorted(row["rows"], key=lambda r: r["ms"])
    for event in entries:
        patterns.setdefault(event["mask"], event["ms"])
        for bit in range(row["branches"]):
            if event["mask"] & (1 << bit):
                first.setdefault(bit, (event["ms"], event["phase"]))
    new = [ms for ms, phase in first.values() if phase == "symbolic"]
    first_false = min((r["ms"] for r in entries if not r["value"]), default=None)
    official = row.get("official")
    late = row.get("confirmation") == "CONFIRMED_PROPERTY_VIOLATION" and row.get("reportedAt", 0) > budget
    gap = None
    if official is not None:
        require(first_false is not None and first_false <= official, "Official without a native false")
        gap = official - first_false
        result = "delayed" if gap > 0 else "direct"
    elif late:
        result = "late_confirmation"
    elif first_false is not None:
        result = "false_only"
    else:
        result = "unconfirmed"

    details = {key: row.get(key) for key in ("name", "seed", "policy", "active", "evidence", "busy",
                                             "exit", "watchdog", "error", "status", "stop", "confirmation",
                                             "pbt", "symbolic", "checks", "unresolved", "omitted",
                                             "branches", "elapsed", "wall", "reportedAt")}
    receipts = row.get("receipts", [])
    details.update(result=result, first_false=first_false, official=official, gap=gap, outcomes=len(first),
                   beyond_prefix=len(new), patterns=len(patterns), first_new=min(new, default=None),
                   batch=min((e["ms"] for e in entries if e["phase"] == "prefix"), default=None),
                   t100=max(ms for ms, phase in first.values()) if len(first) == row["branches"] else None,
                   patterns_all=max(patterns.values()) if len(patterns) * 2 == row["branches"] else None,
                   reroutes=row.get("counts", {}).get("multiStateReroutes"),
                   late_replays=sum(not r["reused"] and (not r["completed"] or r["ms"] is None or r["ms"] > budget)
                                    for r in receipts))
    return details, first


def difference(a, b):
    if a is None or b is None:
        return None
    return a - b


def paired(data):
    trials, pairs, events = [], [], []
    records = data["trials"]
    for i in range(0, len(records), 2):
        left, right = records[i:i+2]
        key = left["name"], left["seed"]
        require(key == (right["name"], right["seed"]), "Mismatched trials")
        require({left["policy"], right["policy"]} == set(ARMS), "Invalid selectors")
        require(left["branches"] == right["branches"], "Mismatched branch universe")
        matched = (left.get("pbt") == right.get("pbt") == data["prefix"]
                   and left["prefixDigest"] == right["prefixDigest"])
        first, stats = {}, {}
        for row in (left, right):
            policy = row["policy"]
            stats[policy], first[policy] = trial(row, data["budget"])
            trials.append(stats[policy])
        pair = dict(name=key[0], seed=key[1], first=left["policy"], matched=matched,
                    busy=left["busy"] or right["busy"],
                    complete=matched and not left.get("error") and not right.get("error"))
        for arm in ARMS:
            other = "MIX" if arm == "HINT" else "HINT"
            pair[arm + "_only"] = len(set(first[arm]) - set(first[other]))
            for keyname in ("result", "outcomes", "patterns", "gap", *METRICS):
                pair[f"{arm}_{keyname}"] = stats[arm][keyname]
        for metric in METRICS:
            pair[f"delta_{metric}"] = difference(stats["HINT"][metric], stats["MIX"][metric])
        pairs.append(pair)

        for bit in range(left["branches"]):
            event = dict(name=key[0], seed=key[1], condition=bit // 2 + 1, outcome=bool(bit % 2),
                         matched=matched, complete=pair["complete"], busy=pair["busy"])
            for arm in ARMS:
                ms, phase = first[arm].get(bit, (None, None))
                event[arm + "_ms"] = ms
                event[arm + "_phase"] = phase
            event["delta_ms"] = difference(event["HINT_ms"], event["MIX_ms"])
            events.append(event)
    return trials, pairs, events


def compare(rows, field):
    values = [row[field] for row in rows if row[field] is not None]
    return dict(observed=len(values), missing=len(rows) - len(values),
                earlier=sum(x < 0 for x in values), equal=values.count(0), later=sum(x > 0 for x in values),
                median_ms=median(values) if values else None)


def report(out):
    data = read(out / "measurements.json")
    trials, pairs, events = paired(data)
    require((len(trials), len(pairs), len(events)) == (18, 9, 78), "Incomplete schedule")
    save(out / "timing.csv", trials)
    save(out / "pairs.csv", pairs)
    save(out / "events.csv", events)
    summary = dict(budget_ms=data["budget"], pairs=len(pairs), matched=sum(p["matched"] for p in pairs),
                   complete=sum(p["complete"] for p in pairs), busy=sum(p["busy"] for p in pairs),
                   delta="HINT minus MIX in ms. Negative means earlier HINT. Missing observations excluded.",
                   direct="The first native false and official confirmation have the same timestamp.",
                   delayed="A native false precedes official confirmation within the deadline.")
    for arm in ARMS:
        subset = [r for r in trials if r["policy"] == arm]
        states = ("direct", "delayed", "false_only", "late_confirmation", "unconfirmed")
        summary[arm] = dict(active=sum(r["active"] == arm for r in subset),
                            incomplete=sum(bool(r["error"]) for r in subset),
                            outcomes=sum(r["outcomes"] for r in subset),
                            beyond_prefix=sum(r["beyond_prefix"] for r in subset),
                            patterns=sum(r["patterns"] for r in subset),
                            results={state: sum(r["result"] == state for r in subset) for state in states})
        for metric in METRICS:
            seen = [r[metric] for r in subset if r[metric] is not None]
            summary[arm][metric] = dict(n=len(seen), median_ms=median(seen) if seen else None)
    for name, eligible in (("matched", lambda p: p["matched"]), ("complete", lambda p: p["complete"]),
                           ("quiet", lambda p: p["complete"] and not p["busy"])):
        group = [p for p in pairs if eligible(p)]
        metrics = {m: compare(group, "delta_" + m) for m in METRICS}
        additional = [e for e in events if eligible(e) and e["MIX_phase"] != "prefix" and e["HINT_phase"] != "prefix"]
        metrics["beyond_prefix"] = compare(additional, "delta_ms")
        summary["delta_" + name] = metrics
    (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    print("Confirmed", {a: summary[a]["official"]["n"] for a in ARMS})
    print("Paired official times (HINT minus MIX)", summary["delta_matched"]["official"])
