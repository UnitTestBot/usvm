"""Compare only vanilla fast-check P and PBT followed by HINT. Never pool the panels."""
from collections import Counter, defaultdict
import csv
from hashlib import sha256
import json
from pathlib import Path
from statistics import median
import sys


def read(path):
    return json.loads(path.read_bytes())


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def table(file, items):
    with file.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=items[0].keys(), lineterminator="\n")
        writer.writeheader()
        writer.writerows(items)


def write(file, obj):
    file.write_text(json.dumps(obj, indent=2, ensure_ascii=False, allow_nan=False) + "\n")


def values(row, field):
    if not row.get("checked"):
        return set()
    if field == "target":
        return {"hit"} if row.get("hit") else set()
    return set(row["branches"])


def rate(count, total):
    return round(100 * count / total, 3) if total else None


def effect(p, g, total):
    return dict(denominator=total, p=len(p), g=len(g), pRate=rate(len(p), total), gRate=rate(len(g), total),
                points=rate(len(g)-len(p), total), relative=rate(len(g)-len(p), len(p)),
                gained=len(g-p), lost=len(p-g), common=len(g & p))


def calculate(pairs, terms, field):
    items = defaultdict(list)
    by_seed = dict(P=set(), G=set())
    by_term = dict(P=set(), G=set())
    results = []
    repeated = 0
    for (term, seed), pair in pairs.items():
        counts = {}
        for arm in ("P", "G"):
            hits = values(pair[arm], field)
            by_seed[arm].update((term, seed, x) for x in hits)
            by_term[arm].update((term, x) for x in hits)
            counts[arm] = len(hits)
        results.append(counts["G"] - counts["P"])
        items[term].append(results[-1])
        repeated += terms[term] if field == "branches" else 1
    total = sum(terms[t] if field == "branches" else 1 for t in items)
    full = effect(by_seed["P"], by_seed["G"], repeated)
    unique = effect(by_term["P"], by_term["G"], total)
    changes = {term: sum(nums)/len(nums) for term, nums in items.items()}
    return dict(trials=full, union=unique, wins=sum(x>0 for x in results),
                ties=results.count(0), losses=sum(x<0 for x in results),
                improvedClients=sorted(t for t, v in changes.items() if v>0),
                lostClients=sorted(t for t, v in changes.items() if v<0),
                winsAllSeeds=sorted(t for t, v in items.items() if len(v) == 3 and min(v)>0))


def paired(group, terms):
    return {field: calculate(group, terms, field) for field in ("branches", "target")}


def audit(work, pairs):
    assert digest(work / "jobs.jsonl") == read(work / "pins.json")["jobs"]
    inventory = list(map(json.loads, (work / "jobs.jsonl").read_bytes().splitlines()))
    assert len(inventory) == 2 * len(pairs)
    hint = read(work.parent/"build.json")["updated"]["usvm-ts-pbt.jar"]
    for index in range(0, len(inventory), 2):
        left, right = inventory[index:index+2]
        assert left["arm"] + right["arm"] == ("PG" if index % 4 == 0 else "GP")
        assert (left["term"], left["seed"]) == (right["term"], right["seed"])
        controls = []
        for job in (left, right):
            folder = work / job["label"]
            row = pairs[job["term"], job["seed"]][job["arm"]]
            proc = read(folder / "process.json")
            assert proc["hintSha256"] == hint and proc["label"] == job["label"]
            assert digest(folder / "request.json") == job["sha256"] == proc["sha256"]
            if "campaignSha256" in proc:
                assert digest(folder / "campaign.json") == proc["campaignSha256"] == row["campaignSha256"]
            else:
                assert not row["checked"]
            req = read(folder / "request.json")
            assert "inputSampling" not in req["configuration"] and "generator" not in req["property"]
            assert req["configuration"]["timeoutMillis"] == 18000
            assert req["configuration"]["seed"] == row["seed"]
            assert req["mode"] == ("PBT_ONLY" if row["arm"]=="P" else "COVERAGE_FEEDBACK")
            assert req["configuration"]["numRuns"] == (1_000_000 if row["arm"]=="P" else 160)
            controls.append((req["sourceRoot"], req["property"], dict(req["configuration"], numRuns=0)))
            row["firstArm"] = left["arm"]
            if row["arm"] == "G":
                assert req["pbtAllocationMillis"] == 6000
                row["strict"] = (row["strict"] and row.get("unresolved") == 0
                                 and row.get("exit") == 0 and row.get("stop") == "COMPLETED")
            assert len(row["branches"]) == len(set(row["branches"]))
        assert controls[0] == controls[1]


def load_panel(work, name):
    output = work / "report"
    cases = defaultdict(dict)
    for row in read(output / "runs.json"):
        key = row["term"], row["seed"]
        assert row["arm"] not in cases[key]
        cases[key][row["arm"]] = row

    if name == "eight":
        terms = read(output / "denominators.json")
        assert (len(terms), sum(terms.values())) == (8, 348)
    else:
        sites = output / "receipts/paired/source"
        terms = {p.stem: 2*len(read(p)["conditions"]) for p in sites.glob("*.json")}
        assert (len(terms), sum(terms.values())) == (10, 248)
    assert set(terms) == {t for t, _ in cases}
    assert all(n == 3 for n in Counter(t for t, _ in cases).values())
    assert all(set(pair) == {"P", "G"} for pair in cases.values())
    audit(work, cases)
    return cases, terms


def join_direct(path, cases, terms):
    records = read(path / "runs.json")
    direct = {(r["term"], r["seed"]): r for r in records}
    assert len(direct) == len(records) and direct.keys() == cases.keys()
    result = {}
    for key, p in direct.items():
        ref, g = cases[key]["P"], cases[key]["G"]
        assert p["arm"] == "P"
        if p["checked"]:
            assert p["denominator"] == terms[key[0]]
            assert set(p["branches"]) == set(p["firstTimes"])
            assert all(0 <= ms <= 18000 for ms in p["firstTimes"].values())
            if ref.get("prefix"):
                assert p["prefix"] == ref["prefix"]
            if g.get("prefix"):
                assert p["prefix"] == g["prefix"]
                assert p["prefixBranches"] == g["prefixBranches"] and p["prefixTarget"] == g["prefixTarget"]
            if ref["checked"] and ref["counts"].get("pbt", 0) <= p["counts"]["pbt"]:
                assert values(ref, "branches") <= values(p, "branches"), key
                assert not ref["hit"] or p["hit"], key
        result[key] = dict(P=p, G=g)
    return result


def pair_info(name, key, pair, denominator, *, same, strict, direct):
    p, g = pair["P"], pair["G"]
    new_sites = values(g, "branches") - values(p, "branches")
    lost_sites = values(p, "branches") - values(g, "branches")
    exceeds = None
    if same and "firstTimes" in g and len(new_sites) > len(lost_sites):
        exceeds = sorted(g["firstTimes"].values())[len(p["branches"])]
    row = dict(panel=name, client=key[0], seed=key[1], matched=same, strict=strict,
               active=g.get("active"), first="separate" if direct else p["firstArm"], denominator=denominator,
               added=" ".join(sorted(new_sites)), lost=" ".join(sorted(lost_sites)),
               prefixOutcomes=len(g["prefixBranches"]) if same else None,
               prefixTarget=int(g["prefixTarget"]) if same else None,
               hybridTargetMs=(g.get("first") or {}).get("at"),
               directTargetMs=(p.get("first") or {}).get("at") if direct else None,
               hybridExceedsFinalPbtMs=exceeds)
    for arm in ("P", "G"):
        r = pair[arm]
        row[arm+"Draws"] = r.get("counts", {}).get("pbt")
        row[arm+"Outcomes"] = len(r["branches"]) if r["checked"] else None
        row[arm+"Target"] = int(bool(r["hit"])) if r["checked"] else None
        row[arm+"Status"] = r.get("status") or r.get("stop")
        row[arm+"Stop"] = r.get("stop")
        row[arm+"Error"] = r.get("error")
        row[arm+"Exit"] = r.get("exit")
        row[arm+"WallMs"] = r.get("wallMs")
        row[arm+"Unresolved"] = r.get("unresolved")
    return row


def distribution(draws):
    if not draws:
        return {}
    return dict(n=len(draws), minimum=min(draws), median=median(draws), maximum=max(draws), total=sum(draws))


def by_client(name, cases, terms, matched):
    clients = []
    for term, denominator in sorted(terms.items()):
        subset = {k:v for k,v in cases.items() if k[0] == term}
        result = paired(subset, terms)
        b, t = result["branches"], result["target"]
        clients.append(dict(panel=name, client=term, denominator=denominator, matched=sum(k in matched for k in subset),
                            pbt=b["union"]["p"], hybrid=b["union"]["g"], points=b["union"]["points"],
                            added=b["union"]["gained"], lost=b["union"]["lost"],
                            pbtTargets=t["trials"]["p"], hybridTargets=t["trials"]["g"],
                            wins=b["wins"], ties=b["ties"], losses=b["losses"]))
    return clients


def summarize(name, cases, terms, *, direct):
    matched, strict, active, timed, baseline = {}, {}, {}, {}, {}
    details = []
    for key, pair in sorted(cases.items()):
        p, g = pair["P"], pair["G"]
        same = (p["checked"] and g["checked"] and bool(p.get("prefix")) and p["prefix"] == g.get("prefix")
                and g["counts"]["pbt"] == 160)
        if same:
            matched[key] = pair
            if g.get("hint"):
                active[key] = pair
            if p["strict"] and g["strict"]:
                strict[key] = pair
            if g["wallMs"] <= 18000:
                timed[key] = pair
            prefix = dict(checked=True, branches=g["prefixBranches"], hit=g["prefixTarget"])
            assert values(prefix, "branches") <= values(p, "branches") & values(g, "branches")
            assert values(prefix, "target") <= values(p, "target") & values(g, "target")
            baseline[key] = dict(P=prefix, G=g)
        details.append(pair_info(name, key, pair, terms[key[0]], same=same, strict=key in strict, direct=direct))

    summary = {}
    for label, sample in (("scheduled", cases), ("matched", matched), ("active", active),
                          ("strict", strict), ("hybridProcessWithin18s", timed), ("prefixVsHybrid", baseline)):
        summary[label] = dict(n=len(sample), **paired(sample, terms))
    summary["pbtDraws"] = distribution([v["P"]["counts"]["pbt"] for v in matched.values()])
    summary["scheduledPbtDraws"] = distribution([v["P"].get("counts", {}).get("pbt", 0) for v in cases.values()])
    rows = [r for pair in cases.values() for r in pair.values()]
    hybrids = [r for r in rows if r["arm"] == "G"]
    summary["activeSelector"] = Counter(r.get("active") or "missing" for r in hybrids)
    summary["statuses"] = {a: Counter(r.get("status") or r.get("stop") or "missing"
                                     for r in rows if r["arm"] == a) for a in ("P", "G")}
    summary["stop"] = {a: Counter(r.get("stop") or "missing" for r in rows if r["arm"] == a) for a in ("P", "G")}
    summary["hybridExit"] = Counter(r.get("exit") for r in hybrids)
    summary["hybridUnresolved"] = sum(bool(r.get("unresolved")) for r in hybrids)
    summary["hybridOver18sProcess"] = sum((r.get("wallMs") or 0) > 18000 for r in hybrids)
    summary["checked"] = sum(r["checked"] for r in rows)
    summary["failed"] = [r["label"] for r in rows if not r["checked"]]
    summary["hybridExceedsFinalPbtMs"] = distribution([row["hybridExceedsFinalPbtMs"] for row in details
                                                       if row["hybridExceedsFinalPbtMs"] is not None])
    summary["targetMs"] = {a: distribution([pair[a]["first"]["at"] for pair in matched.values() if pair[a]["hit"]])
                           for a in (("P", "G") if direct else ("G",))}
    if direct:
        first100 = {k: dict(P=dict(checked=v["P"]["checked"], branches=v["P"].get("standardBranches", []),
                                   hit=v["P"].get("standardTarget")), G=v["G"]) for k, v in cases.items()}
        summary["first100VsHybrid"] = dict(n=len(first100), **paired(first100, terms))
        common = [(pair["P"]["first"]["at"], pair["G"]["first"]["at"]) for pair in matched.values()
                  if pair["P"]["hit"] and pair["G"]["hit"]]
        summary["commonTargetPbtFirst"] = sum(p < g for p,g in common)
        summary["commonTargets"] = len(common)
    return summary, details, by_client(name, cases, terms, matched)


def main():
    root = Path(sys.argv[1])
    names = sys.argv[2:] or ["eight", "ten", "fast", "direct_ten", "ten_clock", "direct_clock"]
    summary, per_pair, per_client, tables = {}, [], [], {}
    sources = {"fast": "eight", "direct_ten": "ten", "direct_clock": "ten_clock"}
    for name in names:
        source = sources.get(name, name)
        if source not in tables:
            tables[source] = load_panel(root / source, source)
        cases, terms = tables[source]
        if name in sources:
            folder = "direct_ten" if name == "direct_clock" else name
            cases = join_direct(root / folder, cases, terms)
        stats, details, clients = summarize(name, cases, terms, direct=name in sources)
        summary[name] = stats
        per_pair.extend(details)
        per_client.extend(clients)
        for label in ("scheduled", "matched", "strict"):
            group = stats[label]
            print(name, label, group["n"], group["branches"]["union"], group["target"]["union"])
    write(root / "comparison.json", summary)
    table(root / "pairs.csv", per_pair)
    table(root / "clients.csv", per_client)


if __name__ == "__main__":
    assert __debug__
    main()
