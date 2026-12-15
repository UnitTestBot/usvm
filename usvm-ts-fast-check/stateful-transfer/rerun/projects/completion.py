"""Separate campaign completion, solver status, strict admission and branch coverage."""
from collections import Counter

from compare import supported
from launch import read


def recount(row):
    complete_prefix = row["arm"] == "U" or row["prefixSize"] == 160
    selected = row["arm"] != "G" or row["hint"]
    success = row["exit"] == 0 and not row["watchdog"] and not row["pbtFailure"]
    in_time = row["stop"] == "COMPLETED" and row["elapsedMs"] <= 18_000
    solved = row["status"] == "NO_VIOLATION_REACHED" and row["unresolved"] == 0
    accepted = row["checked"] and not row["discarded"] and not any(row["omissions"].values())
    assert row["strict"] == (complete_prefix and selected and success and in_time and solved and accepted)


def totals(group):
    return dict(n=len(group), strict=sum(r["strict"] for r in group), checked=sum(r["checked"] for r in group),
                late=sum(r["wallMs"] > 18_000 for r in group), status=dict(Counter(r["status"] for r in group)),
                stop=dict(Counter(r["stop"] for r in group)),
                joint=dict(Counter(f"{r['stop']}/{r['status']}" for r in group)))


def contrast(group, other):
    wins = [t for t in group if t["G"]["strict"] and not t[other]["strict"]]
    losses = [t for t in group if t[other]["strict"] and not t["G"]["strict"]]
    counts = Counter(t["G"]["term"] for t in wins)
    return dict(gOnly=len(wins), otherOnly=len(losses), winProjects=len(counts),
                allThree=sum(n == 3 for n in counts.values()),
                winAgainst=dict(Counter(t[other]["status"] for t in wins)),
                lossesWith=dict(Counter(t["G"]["status"] for t in losses)))


def analyze(bases):
    trials, rows = [], []
    for cohort, base in zip(("main", "extra"), bases):
        for trial in read(base / "trials.json"):
            if not supported(trial):
                continue
            trials.append(trial)
            row = dict(cohort=cohort, project=trial["G"]["project"], seed=trial["G"]["seed"], hint=trial["G"]["hint"])
            for a in "USG":
                recount(trial[a])
                for field in ("status", "stop", "strict", "checked", "prefixSize", "unresolved", "wallMs"):
                    row[a + "_" + field] = trial[a][field]
            rows.append(row)

    result = dict(rows=rows)
    for key, group in (("all", trials), ("hint", [t for t in trials if t["G"]["hint"]])):
        arms = {a:totals([t[a] for t in group]) for a in "USG"}
        result[key] = dict(arms=arms, comparisons={a:contrast(group, a) for a in "US"})
    return result
