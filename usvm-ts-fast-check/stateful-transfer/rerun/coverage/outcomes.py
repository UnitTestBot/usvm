"""Score #714 HINT campaigns against saved direct Node fast-check controls, outside the timer."""
import argparse
from contextlib import contextmanager
import json
from pathlib import Path
import sys
from types import ModuleType

from campaign import ARMS, CLIENTS, N, inspect, inspect_artifact, read, requests, sha

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "plain"))
import direct_ten as direct
from analyze import INVALID, admitted, checker, load_attempt, replay, score
from ten import totals


@contextmanager
def verifier(archive, destination):
    if destination:
        destination.mkdir(parents=True)
        with checker(archive, destination) as tools:
            yield tools
    else:
        # opened() checks the fixed study digest before any code is loaded.
        checks = ModuleType("campaign_checks")
        exec(archive.read(direct.BASE + "campaign_checks.py"), vars(checks))
        yield checks, None


def groups(receipt, spec, conditions):
    assert receipt["target"] == spec["target"] and receipt["text"] == spec["target"]["text"]
    assert receipt["positive"]["hit"] and not receipt["mutations"] and receipt["conditions"] == conditions
    assert (receipt["node"], receipt["typescript"]) == ("v22.23.1", "5.9.2")
    items = {g["name"]: g for g in receipt["groups"]}
    assert len(items) == len(receipt["groups"])
    return items


def control(folder, job, spec):
    folder = folder / job["label"]
    proc = read(folder / "process.json")
    data = (folder / "result.json").read_bytes()
    assert proc["exit"] == 0 and proc["request"] == job["sha256"] and proc["result"] == sha(data)
    assert read(folder / "spec.json") == spec
    raw = json.loads(data)
    assert raw["seed"] == spec["seed"] and raw["budget"] == spec["budget"] == 18000
    assert (raw["node"], raw["fastCheck"], raw["typescript"]) == ("v22.23.1", "4.9.0", "5.9.2")
    assert raw["runs"] >= N and len(raw["prefix"]) == N and raw["digest"] == direct.digest(raw["prefix"])
    assert 0 <= raw["ready"] <= raw["lastAt"] <= spec["budget"]
    items = groups(read(folder / "receipt.json"), spec, raw["conditions"])
    assert all(not g["failures"] and not g["rejected"] for g in items.values())
    universe = {f"{c['at']}-{i}" for c in raw["conditions"] for i in (0, 1)}
    edges, first = set(), None
    for event in raw["discoveries"]:
        item = items[str(event["index"])]
        assert item["n"] == 1 and item["branches"] == event["branches"]
        assert item["hits"] == ([1] if event["hit"] else [])
        assert raw["ready"] <= event["at"] <= raw["lastAt"] and 1 <= event["index"] <= raw["runs"]
        edges.update(item["branches"])
        if first is None and item["hits"]:
            first = event["at"]
    assert edges <= universe and sorted(edges) == raw["branches"] and first == raw["targetAt"]
    prefix = items["prefix"]
    assert prefix["n"] == N
    row = dict(checked=True, branches=sorted(edges), hit=first is not None, counts=dict(pbt=raw["runs"]),
               prefix=raw["digest"], prefixBranches=prefix["branches"], prefixTarget=bool(prefix["hits"]),
               first=None if first is None else dict(phase="pbt", at=first),
               confirmedViolation=False, standard100Branches=items["default100"]["branches"],
               standard100Target=bool(items["default100"]["hits"]))
    return row, universe, raw["conditions"]


def signature(streams):
    # The receipt records 1-based indices. Preserve order, duplicates, outcomes and binary64 values.
    return {phase: (direct.digest([v["xs"] for v in values]), [v["outcome"] for v in values])
            for phase, values in streams.items()}


def guided(plain, campaign, destination, checks, script, entry, hint, arm, data, baseline, conditions):
    _, spec, case, (job, template) = entry
    work, term = plain / "ten", job["term"]
    row = dict(job)
    if campaign is None:
        request, artifact = load_attempt(work, job, template, row, hint)
        meta = inspect_artifact(request, artifact, row)
    else:
        folder = campaign / term / arm
        meta = inspect(folder, arm, data)
        if meta.get("error") or meta.get("watchdog"):
            raise ValueError(meta.get("error") or "watchdog")
        request, artifact = json.loads(data), read(folder / "campaign.json")
        row.update(exit=meta["exit"], campaignSha256=meta["campaignSha256"])

    streams = admitted(checks, request, artifact, row)
    if not meta["completePrefix"] or not row["hint"]:
        return dict(row, checked=False, error="Requires all 160 inputs and active HINT")
    assert row["prefix"] == baseline["prefix"], "Direct and guided fast-check inputs differ"
    key = f"{job['seed']}/{job['mode']}"
    if script:
        inputs = [dict(name=f"{key}/{phase}", inputs=values) for phase, values in streams.items()]
        audit = dict(spec, witness=case["witness"], negative=case["nonWitness"], mutate=False, groups=inputs)
        path = destination / arm / (term + ".json")
        replay(audit, request["nodeExecutable"], script, plain.parents[1] / "selectors/engine", path)
    else:
        if campaign is not None:
            old = dict(job)
            req, saved = load_attempt(work, job, template, old, hint)
            if request != req or signature(streams) != signature(admitted(checks, req, saved, old)):
                raise ValueError("Different inputs or outcomes, use --replay with a fresh directory")
        path = work / "report/receipts" / job["panel"] / (term + ".json")

    items = groups(read(path), spec, conditions)
    # A confirmed property violation is separate from the #714 all-HOLDS coverage sample.
    confirmed = [dict(index=i, xs=v["xs"], outcome=v["outcome"])
                 for i, v in enumerate(streams.get("symbolic", [])) if v["outcome"] in ("FALSE", "THREW")]
    if confirmed:
        native = items[key + "/symbolic"]
        assert not native["rejected"] and native["failures"] == confirmed
        return dict(row, checked=False, confirmedViolation=True, failures=confirmed,
                    error="Confirmed violation outside the all-HOLDS coverage sample")

    # The #714 score excludes partial-path goal checks and uses fresh timestamps even for identical inputs.
    score(row, streams, items)
    assert all(row[k] == baseline[k] for k in ("prefixBranches", "prefixTarget"))
    row["strict"] &= row["unresolved"] == 0 and row["exit"] == 0 and row["stop"] == "COMPLETED"
    row["confirmedViolation"] = False
    if row["first"]:
        first = row["first"]
        first["xs"] = streams[first["phase"]][first["index"] - 1]["xs"]
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plain", type=Path)
    parser.add_argument("campaign", type=Path, nargs="?", help="Omit for an offline check on the two frozen examples")
    parser.add_argument("--replay", type=Path, help="Run independent Node replay in a fresh directory")
    args = parser.parse_args()
    plain = args.plain.resolve()
    hint = read(plain / "build.json")["updated"]["usvm-ts-pbt.jar"]
    plan = read(args.campaign / "plan.json") if args.campaign else dict(panel="ten", terms=CLIENTS, seed=-1435519424)
    if plan["panel"] != "ten" or plan.get("hintSha256", hint) != hint:
        parser.error("Expected #714 ten-panel HINT")
    seed, terms = plan["seed"], plan["terms"]
    arms = ARMS if args.campaign else ("frozen",)
    jobs = dict(requests(plain, "ten", terms, seed))
    assert jobs and len(jobs) == len(terms)
    if args.campaign:
        assert plan["requestSha256"] == {t: sha(data) for t, data in jobs.items()}

    source, saved = plain.parent / "matched-clients", plain / "direct_ten"
    template = [json.loads(line) for line in (source / "jobs.jsonl").read_bytes().splitlines()]
    control_plan = read(saved / "plan.json")
    rows, denominators = {}, {}
    with direct.opened(plain.parents[1] / "directions/real/usvm-pbt-study.zip") as z, verifier(z, args.replay) as tools:
        entries = list(direct.pairs(z, source, plain / "ten", template, control_plan["node"]))
        assert control_plan["jobs"] == [e[0] for e in entries] and control_plan["driver"] == sha(direct.make_driver(z))
        for term, data in jobs.items():
            entry, = [e for e in entries if e[0]["term"] == term and e[0]["seed"] == seed]
            p, universe, conditions = control(saved, *entry[:2])
            rows[term] = dict(P=p)
            denominators[term] = len(universe)
            for arm in arms:
                try:
                    row = guided(plain, args.campaign, args.replay, *tools, entry, hint, arm, data, p, conditions)
                    if row["checked"]:
                        assert set(row["branches"]) <= universe
                    rows[term][arm] = row
                except INVALID as exc:
                    rows[term][arm] = dict(checked=False, error=f"{type(exc).__name__}: {exc}")

    matched = [t for t, r in rows.items() if all(r[a]["checked"] for a in arms)]
    strict = [t for t in matched if all(rows[t][a]["strict"] for a in arms)]

    def summary(keys):
        return {arm: totals({(t, seed): dict(P=rows[t]["P"], G=rows[t][arm]) for t in keys}, denominators)
                for arm in arms}

    report = dict(seed=seed, control="archived direct Node fast-check 18 s", scheduled=len(terms),
                  replay="fresh Node" if args.replay else "archived identical inputs", denominators=denominators,
                  matched=summary(matched), strict=summary(strict), rows=rows)
    print(json.dumps(report, indent=2, allow_nan=False))
    if len(matched) != len(terms):
        raise SystemExit(2)


if __name__ == "__main__":
    main()
