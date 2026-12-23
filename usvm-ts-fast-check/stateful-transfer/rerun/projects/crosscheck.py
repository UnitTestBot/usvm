"""Recount a compare.summarize JSON from campaigns, native receipts and function offsets."""
import argparse
from collections import Counter, defaultdict
from hashlib import sha256
import json
from math import isclose
from pathlib import Path


ARMS = ("P100", "P160", "P", "U", "S", "G")


def read(path):
    return json.loads(path.read_bytes())


def check(label, reported, expected):
    if type(expected) is float:
        equal = isclose(reported, expected, rel_tol=1e-12, abs_tol=1e-12)
    else:
        equal = type(reported) is type(expected) and reported == expected
    if not equal:
        raise ValueError(f"{label}: reported {reported!r}, recounted {expected!r}")


def plan(base):
    jobs = defaultdict(list)
    for name in ("modules.json", "bodies.json"):
        if (base / name).exists():
            for job in read(base / name)["jobs"]:
                jobs[job["term"], job["seed"]].append(job)
    for key, group in jobs.items():
        check(key, sorted(j["arm"] for j in group), sorted("PUSG"))
    return jobs


def symbolic_status(base, job):
    path = base / job["label"] / "campaign.json"
    if not path.is_file():
        return "MISSING"

    symbolic = read(path)["result"].get("symbolic") or {}
    return symbolic.get("status")


def recount(base, row, jobs, scope):
    term, seed = row["term"], row["seed"]
    label = f"{term}/{seed}"
    data = (base / "subjects" / term / "case.json").read_bytes()
    case = json.loads(data)
    check(label, {j["caseSha256"] for j in jobs}, {sha256(data).hexdigest()})
    check(label, row["project"], case["project"])
    check(label, row["kind"], case["kind"])
    conditional = case["negative"] is not None
    check(label, row["conditional"], conditional)

    report = read(base / "receipts" / term / f"{seed}.json")["report"]
    preflight = read(base / "preflight" / f"{term}.json")
    check(label, report["target"], case["target"])
    check(label, report["conditions"], preflight["conditions"])
    check(label, preflight["groups"][0]["hits"], [1])
    check(label, preflight["groups"][0]["n"], 1 + int(conditional))
    offsets = sorted(c["at"] for c in report["conditions"])
    check(label, sorted(scope["at"] + scope["excludedAt"]), offsets)
    check(label, len(set(offsets)), len(offsets))
    check(label, scope["fileDenominator"], 2 * len(offsets))
    sites = set(scope["at"])
    check(label, scope["denominator"], 2 * len(sites))
    check(label, row["denominator"], 2 * len(sites))
    allowed = {f"{at}-{bit}" for at in offsets for bit in (0, 1)}

    groups = {}
    for group in report["groups"]:
        name, size = group["name"], group["n"]
        if name in groups or size <= 0 or group["failures"] or group["rejected"]:
            raise ValueError(f"{label}/{name}: duplicate, empty or invalid native group")
        check(label, group["branches"], sorted(set(group["branches"]) & allowed))
        check(label, group["hits"], sorted(set(group["hits"]) & set(range(1, size + 1))))
        groups[name] = group

    if not {"P/default100", "P/prefix"} <= groups.keys():
        raise ValueError(f"{label}: direct prefix evidence missing")

    edges = {arm: set() for arm in ARMS}
    hits = {arm: False for arm in ARMS}
    checked = dict.fromkeys("USG", False)
    discoveries = {}
    for name, group in groups.items():
        arm, suffix = name.split("/", 1)
        if name in ("P/default100", "P/prefix"):
            arm = "P100" if suffix == "default100" else "P160"
            check(label + "/" + name, group["n"], int(arm[1:]))
        elif arm == "P" and suffix.isdecimal() and int(suffix) > 0:
            check(label + "/" + name, group["n"], 1)
            discoveries[int(suffix)] = group
        elif arm in checked and suffix.startswith("symbolic-") and suffix.removeprefix("symbolic-").isdecimal():
            check(label + "/" + name, group["n"], 1)
            checked[arm] = True
        elif name in ("S/pbt", "G/pbt"):
            checked[arm] = True
            if group["n"] > 160:
                raise ValueError(f"{label}/{name}: too many initial examples")
            if group["n"] == 160:
                for field in ("branches", "hits"):
                    check(label + "/" + name, group[field], groups["P/prefix"][field])
        else:
            raise ValueError(f"{label}: unknown group {name}")
        edges[arm].update(group["branches"])
        hits[arm] |= bool(group["hits"])

    for limit in (100, 160):
        early = [g for index, g in discoveries.items() if index <= limit]
        check(label, edges[f"P{limit}"], {edge for g in early for edge in g["branches"]})
        check(label, hits[f"P{limit}"], any(g["hits"] for g in early))
    local = {f"{at}-{bit}" for at in sites for bit in (0, 1)}
    for arm in ARMS:
        edges[arm] &= local
        check(f"{label}/{arm} branches", row["branches"][arm], sorted(edges[arm]))
        check(f"{label}/{arm} hit", row["hits"][arm], hits[arm])
    for arm, present in checked.items():
        check(f"{label}/{arm} checked", row["arms"][arm]["checked"], present)
    check(label + " checked", row["checked"], all(checked.values()))
    check(label + " checkedG", row["checkedG"], checked["G"])
    return edges, hits, conditional, local, checked


def aggregate(result, observations, section):
    # Namespace each outcome by trial or by project before taking set differences.
    expected = result[section]
    outcomes = {arm: set() for arm in ARMS}
    targets = {arm: set() for arm in ARMS}
    possible, eligible, units = set(), set(), set()
    for trial, (edges, hits, conditional, local, _) in observations.items():
        unit = trial if section == "main" else (trial[0], None)
        units.add(unit)
        possible.update((unit, edge) for edge in local)
        if conditional:
            eligible.add(unit)
        for arm in ARMS:
            outcomes[arm].update((unit, edge) for edge in edges[arm])
            if hits[arm]:
                targets[arm].add(unit)

    check(section + ".n", expected["n"], len(units))
    check(section + ".projects", expected["projects"], len({term for term, _ in units}))
    check(section + ".denominator", expected["denominator"], len(possible))
    check(section + ".targets", expected["targets"], len(eligible))
    denominators = Counter(unit[0] for unit, _ in possible)
    arms = {}
    for arm in ARMS:
        counts = Counter(unit[0] for unit, _ in outcomes[arm])
        rates = [counts[term] / n for term, n in denominators.items()]
        values = dict(total=len(outcomes[arm]), targets=len(targets[arm] & eligible), allTargets=len(targets[arm]),
                      pct=100 * len(outcomes[arm]) / len(possible), projectMean=100 * sum(rates) / len(rates))
        arms[arm] = dict(total=values["total"], targets=values["targets"])
        for field, value in values.items():
            check(f"{section}.{arm}.{field}", expected["arms"][arm][field], value)

    differences = {}
    for baseline in ("P", "S"):
        gain = outcomes["G"] - outcomes[baseline]
        loss = outcomes[baseline] - outcomes["G"]
        more = Counter(key for key, _ in gain)
        less = Counter(key for key, _ in loss)
        larger, smaller = len(more - less), len(less - more)
        values = dict(added=len(gain), missed=len(loss), net=len(gain) - len(loss), larger=larger, smaller=smaller,
                      sameCount=len(units) - larger - smaller, sameSet=len(units - more.keys() - less.keys()),
                      mixed=len(more.keys() & less.keys()), superset=len(more.keys() - less.keys()),
                      subset=len(less.keys() - more.keys()), targetsAdded=len((targets["G"] - targets[baseline]) & eligible),
                      targetsLost=len((targets[baseline] - targets["G"]) & eligible))
        key = "G-" + baseline
        check(f"{section}.{key}", expected["pairs"][key], values)
        group = "trials" if section == "main" else "pooled"
        check(f"comparisons.{baseline}.{group}", result["comparisons"][baseline][group], values)
        differences[key] = [len(gain), len(loss)]
    return dict(n=len(units), denominator=len(possible), targets=len(eligible), arms=arms, addedMissed=differences)


def verify(base, result):
    jobs = plan(base)
    statuses = {key: {j["arm"]: symbolic_status(base, j) for j in group if j["arm"] in "USG"}
                for key, group in jobs.items()}
    excluded = {key for key, arms in statuses.items() if "UNSUPPORTED" in arms.values()}
    eligible = jobs.keys() - excluded

    scopes = read(base / "scopes.json")["cases"]
    observations = {}
    missing = []
    for row in result["rows"]:
        key = row["term"], row["seed"]
        if key not in jobs or key in observations:
            raise ValueError(f"Unscheduled or repeated trial {key}")
        if key in excluded:
            raise ValueError(f"Included UNSUPPORTED trial {key}")
        for arm, status in statuses[key].items():
            check(f"{key}/{arm} status", row["arms"][arm]["status"], status)

        facts = recount(base, row, jobs[key], scopes[row["term"]])
        observations[key] = facts
        for arm, checked in facts[-1].items():
            if not checked:
                missing.append(dict(term=key[0], seed=key[1], arm=arm, checked=False))
    if not observations:
        raise ValueError("No trials supplied")

    complete = observations.keys() == eligible
    if complete:
        attempted_projects = len({term for term, _ in jobs})
        eligible_projects = len({term for term, _ in eligible})
        check("sample", result["sample"], dict(attempted=len(jobs), attemptedProjects=attempted_projects,
                                               excluded=len(excluded), excludedProjects=attempted_projects - eligible_projects))

    for arm in "USG":
        count = sum(m["arm"] == arm for m in missing)
        check(arm + " missing", result["status"][arm]["missing"], count)
        check(arm + " confirmed", result["status"][arm]["confirmed"], len(observations) - count)
    return dict(scheduled=len(jobs), complete=complete, missing=missing,
                main=aggregate(result, observations, "main"), pooled=aggregate(result, observations, "pooled"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("result", type=Path)
    args = parser.parse_args()
    print(json.dumps(verify(args.base, read(args.result))))
