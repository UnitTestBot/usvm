"""Rebuild the paired limit comparison from frozen campaigns and Node receipts."""
import argparse
from collections import Counter, defaultdict
from pathlib import Path

import audit
import compare
import limits
import restart
import retest
from launch import read, sha

OLD = ("prior250", "prior1000")
FRESH = tuple(map(str, limits.LIMITS))
PAIRS = (("prior250", "250"), ("prior1000", "1000"), ("250", "1000"), ("250", "2000"), ("1000", "2000"))
UNKNOWN = "SOLVER_UNKNOWN"


def check_clock(base, trial, arm):
    row = trial[arm]
    folder = base / row["label"]
    clock = read(folder / "clock.json")
    state = {k:row[k] for k in ("status", "stop", "prefixSize")}
    assert clock["state"] == state
    assert clock["request"] == row["requestSha256"]
    assert clock["process"] == sha((folder / "process.json").read_bytes())
    ns = limits.NS_PER_MS
    ran, decided, ended = (clock[k] for k in ("returnedNs", "decisionNs", "elapsedNs"))
    assert clock["startNs"] > 0 and 0 < ran <= decided <= ended
    assert ran / ns + 0.5 >= row["wallMs"] > 0

    attempted = arm == "G" and limits.eligible(state, decided)
    fallback = clock["fallback"]
    assert attempted == (fallback is not None)
    verified = None
    if attempted:
        assert row["checked"]
        assert (ended - decided) / ns + 0.001 >= fallback["wallMs"]
        verified = restart.validate(base, trial, fallback, sha(restart.driver(base)))
    on_time = ended <= limits.BUDGET_MS * ns
    valid = verified is not None and on_time
    fields = dict(processMs=row["wallMs"], decisionMs=round(decided / ns, 3), elapsedMs=round(ended / ns, 3),
                  returnedInBudget=ran <= limits.BUDGET_MS * ns, withinBudget=on_time, attempted=attempted,
                  restartMs=fallback["wallMs"] if attempted else None, credited=valid)
    return fields, verified if valid else None


def batch(bases, *, adapter=None, partial=False, repeat=False):
    """The two previous limits are controls for variability. Only fresh limits define the new cohort."""
    blocks = limits.schedule(bases)
    checks = {base:audit.load_checks(base) for base in bases}
    scopes = {base:read(base / "scopes.json")["cases"] for base in bases}
    previous = {}
    for base in bases:
        groups = list(retest.candidates(base, read(base / "trials.json")))
        retest.planned(base, groups)
        for original, jobs in groups:
            previous[base, original["P"]["term"], original["P"]["seed"]] = jobs

    for base, original, jobs in blocks:
        ready = all((base / job["label"] / "clock.json").exists() for job, _ in jobs)
        if not ready and partial:
            continue
        term, seed = original["P"]["term"], original["P"]["seed"]
        assert ready, (term, seed)
        old = previous[base, term, seed]
        old_jobs = {a:old[a][0] for a in "USG"}
        old_jobs["P"] = old["P"]
        prior = audit.trial(base, None, checks[base], old_jobs, receipts=retest.ROOT + "/receipts")
        assert prior["P"] == original["P"]
        trials = dict(prior250=original, prior1000=prior)
        for label in FRESH:
            subset = {job["arm"]:job for job, _ in jobs if job["solverTimeoutMillis"] == int(label)}
            assert set(subset) == set("USG")
            subset["P"] = old["P"]
            current = audit.trial(base, adapter, checks[base], subset, repeat=repeat,
                                  receipts=f"{limits.ROOT}/{label}/receipts")
            assert current["P"] == original["P"]
            trials[label] = current

        item = read(base / "subjects" / term / "case.json")
        cohort = "main" if base == bases[0] else "extra"
        yield base, item, seed, cohort, scopes[base][term]["at"], trials


def summarize_group(rows):
    group = defaultdict(list)
    for row in rows:
        group[row["arm"]].append(row)
    result = {}
    for arm, items in group.items():
        conditional = [r for r in items if r["conditional"]]
        result[arm] = dict(n=len(items), denominator=sum(r["denominator"] for r in items),
                           total=sum(len(r["edges"]) for r in items), targets=sum(r["hit"] for r in conditional),
                           targetN=len(conditional), status=dict(Counter(r["status"] or "NONE" for r in items)),
                           stop=dict(Counter(r["stop"] for r in items)), strict=sum(r["strict"] for r in items),
                           checked=sum(r["checked"] for r in items), hint=sum(r["hint"] for r in items),
                           unresolved=sum(r["unresolved"] or 0 for r in items),
                           unknownChecks=sum(r["unknownChecks"] or 0 for r in items),
                           noSolverStats=sum(r["unresolved"] is None for r in items))
        if arm == "G" and "attempted" in items[0]:
            credited = [r for r in items if r["credited"]]
            late = [r for r in items if not r["withinBudget"]]
            delivered = [r for r in items if r["withinBudget"]]
            result[arm]["fallback"] = dict(
                triggered=sum(r["attempted"] for r in items), verified=len(credited),
                maxMs=max((r["elapsedMs"] for r in credited), default=None),
                lastDecisionMs=max((r["decisionMs"] for r in credited), default=None),
                affected=sum(bool(r["added"]) for r in credited),
                projects=sorted({r["project"] for r in credited if r["added"]}),
                plus=sum(len(r["added"]) for r in credited), goals=sum(r["goalAdded"] for r in credited),
                late=len(late), lateOutcomes=sum(len(r["edges"]) for r in late),
                lateTargets=sum(r["conditional"] and r["hit"] for r in late),
                deliveredBase=sum(len(r["edges"]) for r in delivered),
                deliveredTotal=sum(len(r["edges"]) + len(r["added"]) for r in delivered),
                deliveredTargets=sum(r["conditional"] and (r["hit"] or r["goalAdded"]) for r in delivered),
                remaining=sum(len(r["pMissed"]) for r in items), beyondP=sum(len(r["beyondP"]) for r in items))
    return result


def difference(left, right):
    index = {(r["term"], r["seed"], r["arm"]):r for r in right}
    before, after, transitions = [], [], Counter()
    added, missed = 0, 0
    for r in left:
        key = r["term"], r["seed"], r["arm"]
        if key not in index:
            continue
        s = index.pop(key)
        assert r["conditional"] == s["conditional"] and r["denominator"] == s["denominator"]
        transitions[(r["status"], s["status"])] += 1
        x, y = set(r["edges"]), set(s["edges"])
        before.append(x)
        after.append(y)
        added += int(r["conditional"] and s["hit"] and not r["hit"])
        missed += int(r["conditional"] and r["hit"] and not s["hit"])

    pairs = list(zip(before, after))
    return dict(n=len(pairs), unchanged=sum(x == y for x, y in pairs),
                added=sum(len(y-x) for x, y in pairs), lost=sum(len(x-y) for x, y in pairs),
                targetsAdded=added, targetsLost=missed,
                becameUnknown=sum(n for (x, y), n in transitions.items() if x != UNKNOWN and y == UNKNOWN),
                fromUnknown={y:n for (x, y), n in transitions.items() if x == UNKNOWN},
                transitions={f"{x}->{y}":n for (x, y), n in transitions.items()})


def unsupported_limits(trials):
    """Keep a common paired sample across all three fresh limits."""
    return [label for label in FRESH if not compare.supported(trials[label])]


def analyze(bases, *, adapter=None, partial=False, repeat=False):
    rows, excluded, direct = [], [], []
    attempted = 0
    for base, item, seed, cohort, sites, trials in batch(bases, adapter=adapter, partial=partial, repeat=repeat):
        attempted += 1
        common = dict(cohort=cohort, project=item["project"], term=item["term"], seed=seed,
                      conditional=item["negative"] is not None, denominator=len(sites)*2)
        universe = {f"{at}-{bit}" for at in sites for bit in (0, 1)}
        clocks = {(k, a):check_clock(base, trials[k], a) for k in FRESH for a in "USG"}
        unsupported = unsupported_limits(trials)
        if unsupported:
            excluded.append(dict(common, limits=unsupported))
            continue

        for label, trial in trials.items():
            if not compare.supported(trial):
                assert label == "prior1000"
                continue
            observation = compare.side_by_side(base, trial, item, sites, function_scope=False)
            edges, hits = observation["branches"], observation["hits"]
            if label == "prior250":
                direct.append(observation)
            for arm in "USG":
                data = trial[arm]
                row = dict(common, label=label, arm=arm, status=data["status"], stop=data["stop"],
                           hint=data["hint"], checked=data["checked"], strict=data["strict"],
                           loadFlags=data.get("loadFlags"), loadSamples=data.get("loadSamples"),
                           prefixSize=data["prefixSize"], unknownChecks=data.get("unknown"),
                           unresolved=data.get("unresolved"), edges=sorted(edges[arm]), hit=hits[arm],
                           added=[], goalAdded=False, pMissed=[], beyondP=[])
                if label in FRESH:
                    fields, extra = clocks[label, arm]
                    row.update(fields)
                    if arm == "G":
                        # No output is attributed to the joint procedure if it returned past its deadline.
                        completed = set(edges[arm]) if fields["withinBudget"] else set()
                        if extra:
                            completed |= set(extra["branches"]) & universe
                            row["added"] = sorted(completed - edges[arm])
                            row["goalAdded"] = common["conditional"] and extra["targetAt"] is not None and not hits[arm]
                        row.update(pMissed=sorted(edges["P"] - completed), beyondP=sorted(completed - edges["P"]))
                rows.append(row)

    groups = {k:[r for r in rows if r["label"] == k] for k in OLD + FRESH}
    assert partial or attempted == 24
    for label in FRESH:
        assert len(groups[label]) == 3 * (attempted - len(excluded))

    def comparisons(a, b, arms):
        return difference([r for r in groups[a] if r["arm"] in arms], [r for r in groups[b] if r["arm"] in arms])

    changes = {f"{a}-{b}":{arm:comparisons(a, b, arm) for arm in ("U", "S", "G", "USG")} for a,b in PAIRS}
    hint = set.intersection(*({(r["term"], r["seed"]) for r in groups[k] if r["arm"] == "G" and r["hint"]}
                              for k in FRESH))
    hint_only = {k:summarize_group([r for r in groups[k] if (r["term"], r["seed"]) in hint]) for k in FRESH}
    return dict(attempted=attempted, excluded=excluded, reference=compare.summarized(direct), changes=changes,
                series={k:summarize_group(group) for k,group in groups.items()}, hintOnly=hint_only, rows=rows)


if __name__ == "__main__":
    if not __debug__:
        raise ValueError("Run without -O")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bases", type=Path, nargs=2)
    parser.add_argument("--adapter", type=Path)
    parser.add_argument("--partial", action="store_true")
    parser.add_argument("--repeat", action="store_true")
    args = parser.parse_args()
    assert not args.repeat or args.adapter is not None
    report = analyze(args.bases, adapter=args.adapter, partial=args.partial, repeat=args.repeat)
    print("Checked blocks", report["attempted"], "excluded", report["excluded"])
    for label in FRESH:
        print(label, {a:(r["total"],r["status"]) for a, r in report["series"][label].items()})
