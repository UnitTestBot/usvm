"""Paired comparisons. A trial is one project and seed, never four independent projects."""
from collections import Counter, defaultdict
from math import prod
from statistics import mean, median

from audit import reference
from launch import SEEDS, read

ARMS = ("P100", "P160", "P", "U", "S", "G", "union", "prefix", "symbolic")
PAIRS = (("G", "P100"), ("G", "P160"), ("G", "P"), ("G", "U"), ("G", "S"), ("G", "union"),
         ("G", "prefix"), ("G", "symbolic"), ("U", "P"), ("S", "U"), ("S", "P"), ("S", "P160"))
LIMITS = (100, 160, 1000, 10000, 100000, 1000000)


def supported(trial):
    return all(trial[a]["status"] != "UNSUPPORTED" for a in "USG")


def representative_terms(families, terms, name):
    keep = set(terms)
    for group in families[name]["groups"]:
        members = [term for term in group["members"] if term in terms]
        keep.difference_update(members[1:])
    return keep


def outcomes(t, universe):
    def edges(arm, key="branches"):
        return set(t[arm][key]) & universe

    branches = {arm: edges(arm) for arm in "PUSG"}
    hits = {arm: t[arm]["hit"] for arm in "PUSG"}
    branches.update(P100=edges("P", "standard100Branches"), P160=edges("P", "prefixBranches"),
                    prefix=edges("G", "prefixBranches"), symbolic=edges("G", "symbolicBranches"))
    hits.update(P100=t["P"]["standard100Target"], P160=t["P"]["prefixTarget"],
                prefix=t["G"]["prefixTarget"], symbolic=t["G"]["symbolicTarget"])
    assert branches["G"] == branches["prefix"] | branches["symbolic"]
    assert hits["G"] == (hits["prefix"] or hits["symbolic"])
    assert branches["P100"] <= branches["P160"] <= branches["P"]
    branches["union"] = branches["U"] | branches["P160"]
    hits["union"] = hits["U"] or hits["P160"]
    return branches, hits


def compare(rows, a, b):
    diffs = Counter()
    gain, loss, additional, missed = 0, 0, 0, 0
    for row in rows:
        x, y = row["branches"][a], row["branches"][b]
        gain += len(x - y)
        loss += len(y - x)
        if x == y:
            diffs["equal"] += 1
        elif x > y:
            diffs["superset"] += 1
        elif x < y:
            diffs["subset"] += 1
        else:
            diffs["mixed"] += 1
        if len(x) != len(y):
            diffs["win" if len(x) > len(y) else "loss"] += 1
        if row["conditional"]:
            hits = row["hits"]
            additional += int(hits[a] and not hits[b])
            missed += int(hits[b] and not hits[a])
    return dict(added=gain, missed=loss, net=gain-loss, larger=diffs["win"], smaller=diffs["loss"],
                sameCount=len(rows)-diffs["win"]-diffs["loss"], sameSet=diffs["equal"], mixed=diffs["mixed"],
                superset=diffs["superset"], subset=diffs["subset"], targetsAdded=additional, targetsLost=missed)


def summarized(rows):
    if not rows:
        return dict(n=0, projects=0)
    denominator = sum(r["denominator"] for r in rows)
    conditional = [r for r in rows if r["conditional"]]
    by_term = defaultdict(list)
    for r in rows:
        by_term[r["term"]].append(r)
    arms = {}
    for arm in ARMS:
        total = sum(len(r["branches"][arm]) for r in rows)
        rates = [mean(len(r["branches"][arm]) / r["denominator"] for r in group) for group in by_term.values()]
        arms[arm] = dict(total=total, pct=100 * total / denominator, projectMean=100 * mean(rates),
                         targets=sum(r["hits"][arm] for r in conditional),
                         allTargets=sum(r["hits"][arm] for r in rows))
    pairs = {f"{a}-{b}": compare(rows, a, b) for a, b in PAIRS}
    return dict(n=len(rows), projects=len(by_term), denominator=denominator, targets=len(conditional),
                arms=arms, pairs=pairs)


def pooled(rows):
    by_term = defaultdict(list)
    for r in rows:
        by_term[r["term"]].append(r)
    result = []
    for term, group in sorted(by_term.items()):
        row = dict(term=term, denominator=group[0]["denominator"], conditional=group[0]["conditional"])
        row["branches"] = {a: set.union(*(r["branches"][a] for r in group)) for a in ARMS}
        row["hits"] = {a: any(r["hits"][a] for r in group) for a in ARMS}
        result.append(row)
    return result


def consistent(rows, a, b):
    """Count projects with gains or losses on one, two, or all three seeds."""
    by_term = defaultdict(list)
    for row in rows:
        by_term[row["term"]].append(row)
    result = {}
    for label, predicate in (
        ("added", lambda r: bool(r["branches"][a] - r["branches"][b])),
        ("missed", lambda r: bool(r["branches"][b] - r["branches"][a])),
        ("larger", lambda r: len(r["branches"][a]) > len(r["branches"][b])),
        ("smaller", lambda r: len(r["branches"][a]) < len(r["branches"][b])),
        ("targetAdded", lambda r: r["conditional"] and r["hits"][a] and not r["hits"][b]),
        ("targetLost", lambda r: r["conditional"] and r["hits"][b] and not r["hits"][a]),
    ):
        counts = Counter(sum(map(predicate, group)) for group in by_term.values())
        result[label] = [counts[i] for i in range(4)]
    return result


def status(trials, arm):
    rows = [t[arm] for t in trials]
    def count(field):
        return dict(Counter(r.get(field) or "NONE" for r in rows))

    return dict(n=len(rows), confirmed=sum(r["checked"] for r in rows), strict=sum(r["strict"] for r in rows),
                status=count("status"), stop=count("stop"), selector=count("active"), evidence=count("evidence"),
                missing=sum(not r["checked"] for r in rows), full=sum(r["prefixSize"] == 160 for r in rows),
                hint=sum(r["hint"] for r in rows), rerouted=sum(bool(r.get("reroutes")) for r in rows),
                loadFlagged=sum(bool(r["loadFlags"]) for r in rows), watchdog=sum(r["watchdog"] for r in rows),
                late=sum(r.get("discarded", 0) for r in rows), skipped=sum(r.get("skipped", 0) for r in rows),
                unresolved=sum(bool(r.get("unresolved")) for r in rows),
                omitted=sum(r.get("omissions", {}).get("symbolicOmittedInputs", 0) for r in rows),
                unchecked=sum(r.get("omissions", {}).get("symbolicUncheckedInputs", 0) for r in rows),
                statusProjects={s: len({r["term"] for r in rows if (r.get("status") or "NONE") == s})
                                for s in count("status")})


def index_of_discoveries(base, t, universe):
    raw = read(base / t["P"]["label"] / "result.json")
    found = {}
    for e in raw["discoveries"]:
        for edge in set(e["branches"]) & universe:
            found.setdefault(edge, e["index"])
    return found


def side_by_side(base, t, item, sites, *, function_scope):
    term, seed = item["term"], t["P"]["seed"]
    universe = {f"{at}-{bit}" for at in sites for bit in (0, 1)}
    branches, hits = outcomes(t, universe)
    domains = [p["domain"] for p in item["property"]["inputs"]]
    size = prod(d["max"] - d["min"] + 1 for d in domains)
    assert 0 < t["P"]["distinctPrefix"] <= min(size, 160)
    match = all(t[arm]["prefixSize"] == 160 for arm in "SG")
    row = dict(term=term, project=item["project"], kind=item["kind"], seed=seed, denominator=len(universe),
               conditional=item["negative"] is not None, branches=branches, hits=hits,
               strict=all(t[a]["strict"] for a in "PUSG"), checked=all(t[a]["checked"] for a in "PUSG"),
               matched=match, strictG=t["G"]["strict"], checkedG=t["G"]["checked"],
               hint=t["G"]["hint"], domain=size, enumerated=t["P"]["distinctPrefix"] == size,
               pRuns=t["P"]["count"], targetIndex=t["P"]["targetIndex"])
    if function_scope:
        found = index_of_discoveries(base, t, universe)
        assert found.keys() == branches["P"]
        row["indices"] = found
        row["pMatch"] = None
        if branches["G"] <= branches["P"] and t["G"]["checked"]:
            row["pMatch"] = max((found[edge] for edge in branches["G"]), default=0)
        row["arms"] = {a: dict(status=t[a]["status"], checked=t[a]["checked"], strict=t[a]["strict"],
                              selector=t[a].get("active"), codes=t[a].get("diagnosticCodes", []),
                              prefix=t[a]["prefixSize"], reroutes=t[a].get("reroutes"), skipped=t[a].get("skipped"))
                       for a in "USG"}
    return row


def budget_check(rows, trials):
    """Sensitivity only. Assign the entire process overhead to startup, even time spent exiting."""
    out = {}
    for arm in "PUSG":
        beyond, hits, excluded, feasible = 0, 0, 0, 0
        for row, trial in zip(rows, trials):
            data = trial[arm]
            beyond += int(data["wallMs"] > 18_000)
            if not data["checked"]:
                continue
            feasible += 1
            # Millisecond clocks are rounded. Charge an additional two milliseconds.
            overhead = max(0, data["wallMs"] - data["elapsedMs"]) + 2
            edges = row["branches"][arm]
            excluded += sum(data["firstTimes"][e] + overhead > 18_000 for e in edges)
            if row["conditional"] and data["hit"] and data["targetMs"] + overhead > 18_000:
                hits += 1
        out[arm] = dict(wallOverBudget=beyond, checked=feasible, excludedOutcomes=excluded, excludedTargets=hits)
    return out


def checkpoints(rows):
    summaries = {}
    for limit in LIMITS:
        subset = [r for r in rows if r["pRuns"] >= limit]
        total, targets, ahead, behind = 0, 0, 0, 0
        for r in subset:
            early = {e for e, index in r["indices"].items() if index <= limit}
            event = r["targetIndex"]
            hit = event is not None and event <= limit
            if limit in (100, 160):
                assert early == r["branches"]["P" + str(limit)] and hit == r["hits"]["P" + str(limit)]
            total += len(early)
            targets += int(r["conditional"] and hit)
            ahead += len(r["branches"]["G"] - early)
            behind += len(early - r["branches"]["G"])
        summaries[str(limit)] = dict(n=len(subset), total=total, targets=targets, added=ahead, lost=behind,
                                     denominator=sum(r["denominator"] for r in subset))
    return summaries


def breakdown(rows):
    result = {}
    for baseline in ("P100", "P160", "P", "U", "S", "union"):
        result[baseline] = dict(trials=compare(rows, "G", baseline), pooled=compare(pooled(rows), "G", baseline),
                                consistency=consistent(rows, "G", baseline))
    return result


def freeze_row(row):
    branches = {a: sorted(edges) for a, edges in row["branches"].items()}
    return dict(row, branches=branches)


def summarize(base, trials):
    attempted = len(trials)
    attempted_projects = len({t["P"]["term"] for t in trials})
    trials = [t for t in trials if supported(t)]
    assert trials
    sample = dict(attempted=attempted, attemptedProjects=attempted_projects, excluded=attempted-len(trials),
                  excludedProjects=attempted_projects-len({t["P"]["term"] for t in trials}))
    families, scopes = read(base / "families.json"), read(base / "scopes.json")["cases"]
    files, rows, cases = [], [], {}
    selected = {r["term"]: r for r in read(base / "selection.json")["accepted"]}
    n = 22 if (base / "exclude.json").exists() else 95
    assert len(selected) == n and len({r["tokenHash"] for r in selected.values()}) == n
    for t in trials:
        term = t["P"]["term"]
        item = read(base / "subjects" / term / "case.json")
        scope = scopes[term]
        pre = reference(base, item)
        all_sites = {c["at"] for c in pre["conditions"]}
        local = set(scope["at"])
        assert local <= all_sites and local and len(local) * 2 == scope["denominator"]
        assert all_sites - local == set(scope["excludedAt"]) and scope["fileDenominator"] == len(all_sites) * 2
        if item["kind"] in ("numeric", "encoded"):
            assert selected[term]["tokenHash"] == item["origin"]["tokenHash"] and local == all_sites

        files.append(side_by_side(base, t, item, all_sites, function_scope=False))
        row = side_by_side(base, t, item, local, function_scope=True)
        rows.append(row)
        origin = scope.get("origin", {})
        cases[term] = dict(project=item["project"], revision=item["revision"], kind=item["kind"],
                           name=scope["name"], sites=[s for s in pre["conditions"] if s["at"] in local],
                           module=item["target"]["module"], line=origin.get("target", item["target"])["line"],
                           license=item.get("origin", {}).get("license"), sourceSha256=origin.get("sha256", item["pins"][item["target"]["module"]]),
                           corpus=origin.get("corpus", item["kind"]),
                           origin=item.get("origin", {}).get("file"), note=item["note"])

    by_term = defaultdict(list)
    for row in rows:
        by_term[row["term"]].append(row)
    complete = {term for term, group in by_term.items() if len(group) == len(SEEDS)}
    subsets = {kind: [r for r in rows if r["kind"] == kind] for kind in ("module", "transfer", "numeric", "encoded")}
    for name in ("alpha", "normalized", "reviewed", "owners"):
        keep = representative_terms(families, by_term, name)
        subsets[name] = [r for r in rows if r["term"] in keep]
    for label in ("checked", "strict", "matched", "strictG", "checkedG", "hint"):
        subsets[label] = [r for r in rows if r[label]]
    subsets["allStrictSeeds"] = [r for r in rows if r["term"] in complete and all(x["strict"] for x in by_term[r["term"]])]
    subsets["large"] = [r for r in rows if r["domain"] > 160]
    subsets["multiIf"] = [r for r in rows if r["denominator"] > 2]
    subsets["noTestHelper"] = [r for r in rows if r["term"] != "fn-tensorflow-tfjs"]
    subsets["conditional"] = [r for r in rows if r["conditional"]]
    subsets["noEnumeration"] = [r for r in rows if not r["enumerated"]]
    subsets["fullModules"] = [r for r in rows if r["kind"] in ("module", "transfer")]
    subsets["bodies"] = [r for r in rows if r["kind"] in ("numeric", "encoded")]
    subsets["symbolicAvailable"] = [r for r in rows if r["arms"]["U"]["checked"]]
    subsets["noEngineFailure"] = [r for r in rows if all(r["arms"][a]["status"] != "ENGINE_FAILURE" for a in "USG")]
    usable = {"NO_VIOLATION_REACHED", "SOLVER_UNKNOWN"}
    subsets["withUnknown"] = [r for r in rows if all(r["arms"][a]["status"] in usable for a in "USG")]
    for seed in SEEDS:
        subsets[str(seed)] = [r for r in rows if r["seed"] == seed]

    p_calls = [r["pRuns"] for r in rows]
    p_match = [r["pMatch"] for r in rows if r["pMatch"] is not None]
    return dict(sample=sample, main=summarized(rows), pooled=summarized(pooled(rows)), files=summarized(files),
                pooledFiles=summarized(pooled(files)), comparisons=breakdown(rows),
                status={arm: status(trials, arm) for arm in "USG"}, budgetCheck=budget_check(rows, trials),
                direct=dict(min=min(p_calls), median=median(p_calls), max=max(p_calls), total=sum(p_calls),
                            matched=len(p_match), medianMatch=median(p_match) if p_match else None,
                            enumerated=sum(r["enumerated"] for r in rows)),
                checkpoints=checkpoints(rows), subsets={name: summarized(group) for name, group in subsets.items()},
                cases=cases, rows=[freeze_row(r) for r in rows])
