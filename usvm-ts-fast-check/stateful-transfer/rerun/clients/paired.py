"""Paired #714 target and if-outcome contrasts for two generators on identical seeds."""
from collections import Counter, defaultdict
from statistics import median

from study import WAVES

ARMS = ("sP", "sG", "aP", "aG")


def aggregate(cases, *, crossings=False):
    result = dict(n=len(cases))
    for field in ("target", "branches"):
        observed = {arm: set() for arm in ARMS}
        for (term, seed), rows in cases.items():
            for arm, row in rows.items():
                if not row["checked"]:
                    continue
                extra = row.get("crossing", {}) if crossings else {}
                if field == "target":
                    if row["hit"] or extra.get("hit"):
                        observed[arm].add((term, seed, 1))
                else:
                    sites = set(row["branches"]).union(extra.get("branches", []))
                    observed[arm].update((term, seed, site) for site in sites)

        counts = {arm: len(sites) for arm, sites in observed.items()}
        for left, right in (("sG", "sP"), ("aG", "aP"), ("aP", "sP"), ("aG", "sG")):
            a, b = observed[left], observed[right]
            counts[left + right] = [len(a - b), len(b - a)]
        counts["contrast"] = (counts["sG"] - counts["sP"]) - (counts["aG"] - counts["aP"])
        counts["unique"] = {arm: len({(t, i) for t, _, i in sites}) for arm, sites in observed.items()}
        result[field] = counts
    return result


def arm_summary(rows):
    times = [r["elapsedMs"] for r in rows if "elapsedMs" in r]
    counts = [r.get("counts", {}) for r in rows if r["checked"]]
    return dict(attempts=len(rows), checked=sum(r["checked"] for r in rows),
                errors=sum(bool(r.get("error")) for r in rows), strict=sum(r["strict"] for r in rows),
                status=Counter(r.get("status") or r.get("stop") or "unavailable" for r in rows),
                inputs=sum(c.get("pbt", 0) + c.get("symbolic", 0) for c in counts),
                runs=sum(c.get("pbt", 0) for c in counts), medianMs=median(times) if times else None)


def summarize(rows):
    cases = defaultdict(dict)
    projects = {}
    for row in rows:
        key = row["term"], row["seed"]
        cases[key][row["wave"][0] + row["arm"]] = row
        assert projects.setdefault(row["term"], row["project"]) == row["project"]
    assert len(rows) == 120 and len(cases) == 30 and all(set(r) == set(ARMS) for r in cases.values())

    unmatched, matched, strict, hint = [], {}, {}, {}
    prefixes = {wave: dict(target=0, branches=0) for wave in WAVES}
    for key, arms in cases.items():
        complete = True
        for wave in WAVES:
            p, g = arms[wave[0] + "P"], arms[wave[0] + "G"]
            if g["checked"]:
                prefixes[wave]["target"] += int(bool(g.get("prefixTarget")))
                prefixes[wave]["branches"] += len(g.get("prefixBranches") or [])

            # Each G must reproduce its own generator's first 160 P draws.
            np, ng = (arm.get("counts", {}).get("pbt", 0) for arm in (p, g))
            same = p["checked"] and g["checked"] and p.get("prefix") and p["prefix"] == g.get("prefix")
            if ng != 160 or not same:
                unmatched.append([wave, *key, np, ng])
                complete = False
        if complete:
            matched[key] = arms
            if all(r["strict"] for r in arms.values()):
                strict[key] = arms
            if all(arms[a].get("hint") for a in ("sG", "aG")):
                hint[key] = arms

    by_arm = {arm: [case[arm] for case in cases.values()] for arm in ARMS}
    by_term = {t: aggregate({k: r for k, r in cases.items() if k[0] == t}) for t in projects}
    by_project, leave_out = {}, {}
    for project in sorted(set(projects.values())):
        by_project[project] = aggregate({k: r for k, r in cases.items() if projects[k[0]] == project})
        remaining = {k: r for k, r in cases.items() if projects[k[0]] != project}
        leave_out[project] = aggregate(remaining)["target"]

    return dict(all=aggregate(cases), matched=aggregate(matched), matchedActiveHint=aggregate(hint),
                strict=aggregate(strict), includingCrossings=aggregate(cases, crossings=True),
                unmatched=unmatched, prefixes=prefixes, cases=by_term, projects=by_project,
                leaveOneProjectOut=leave_out, arms={a: arm_summary(rs) for a, rs in by_arm.items()},
                activeG={a: Counter(r.get("active") or "unavailable" for r in by_arm[a]) for a in ("sG", "aG")})
