"""Direct Node fast-check control for the ten #714 clients, with replay outside the budget."""
import argparse
import json
from pathlib import Path
from statistics import median
import struct
import subprocess
import time

from ten import checked, load, verify
from analyze import admitted, checker, load_attempt, replay
from study import BASE, STUDY, opened, read, save, sha


BUDGET = 18000
PREFIX = 160


def frozen(path, obj):
    if path.exists():
        assert load(path) == obj, path
    else:
        save(path, obj)


def make_driver(z):
    prelude, sep, _ = z.read(BASE + "replay.cjs").partition(b"function fresh() {")
    assert sep and b"function instantiate(subject)" in prelude and b"ts.isIfStatement" in prelude
    return prelude + b"\n" + Path(__file__).with_name("fast.cjs").read_bytes()


def pairs(z, source, work, jobs, node):
    items = list(checked(z, source, work, jobs))
    guided = {(j["term"], j["seed"]): (j, template) for j, template in items if j["arm"] == "G"}
    for job, _ in items:
        if job["arm"] != "P":
            continue

        panel, term = job["panel"], job["term"]
        other, template = guided.pop((term, job["seed"]))
        p = load(work / job["label"] / "request.json")
        g = load(work / other["label"] / "request.json")
        assert p["nodeExecutable"] == g["nodeExecutable"] == node
        assert p["sourceRoot"] == g["sourceRoot"] and p["property"] == g["property"]
        assert dict(p["configuration"], numRuns=PREFIX) == g["configuration"]
        assert "inputSampling" not in p["configuration"] and p["configuration"]["timeoutMillis"] == BUDGET
        prop = p["property"]
        assert not prop.get("precondition") and not prop.get("generator")
        domains = [item["domain"] for item in prop["inputs"]]
        assert all(d["kind"] == "integer" and d["min"] <= d["max"] for d in domains)

        case, = [c for c in read(z, panel + "/manifest.json") if c["id"] == term]
        target, = [r["location"] for r in read(z, panel + "/native.json")["results"] if r["id"] == term]
        sources = p["configuration"]["inputExportRequest"]["sources"]
        assert case["sourceSha256"] == {pin["module"]: pin["sha256"] for pin in sources}
        # Keep both controls and the hybrid's answers out of the measured process.
        spec = dict(root=p["sourceRoot"], pins=case["sourceSha256"], target=target, domains=domains,
                    method=prop["predicate"], seed=job["seed"], budget=BUDGET)
        yield job, spec, case, (other, template)
    assert not guided


def collect(job, spec, adapter, out, driver, node):
    folder = out / job["label"]
    record = folder / "process.json"
    raw = folder / "result.json"
    frozen(folder / "spec.json", spec)
    if record.exists():
        old = load(record)
        assert old["request"] == job["sha256"] and old["result"] == sha(raw.read_bytes())
        return False

    command = [node, str(driver), str(adapter), str(folder / "spec.json"), str(adapter)]
    with raw.open("xb") as stdout, (folder / "stderr").open("xb") as stderr:
        started = time.monotonic()
        try:
            process = subprocess.run(command, stdout=stdout, stderr=stderr, timeout=32)
            code = process.returncode
        except subprocess.TimeoutExpired:
            code = "timeout"
        wall = 1000 * (time.monotonic() - started)

    save(record, dict(request=job["sha256"], result=sha(raw.read_bytes()), exit=code, wallMs=wall))
    print(job["label"], code, round(wall), flush=True)
    if code != 0:
        raise RuntimeError(f"See {folder}/stderr. The failed attempt was preserved.")
    return True


def guided_prefix(work, guided, checks, hint):
    job, template = guided
    record = work / job["label"] / "process.json"
    if not record.is_file() or not load(record).get("campaignSha256"):
        return None
    row = dict(job)
    request, campaign = load_attempt(work, job, template, row, hint)
    streams = admitted(checks, request, campaign, row)
    return [e["xs"] for e in streams.get("pbt", [])]


def digest(xs):
    return sha(b"".join(struct.pack(">d", value) for values in xs for value in values))


def group(name, values):
    return dict(name=name, inputs=[dict(xs=xs, outcome="HOLDS") for xs in values])


def audit(result, spec, case, node, engine, script, folder):
    prefix = result["prefix"]
    events = result["discoveries"]
    groups = [group("prefix", prefix), group("default100", prefix[:100])]
    groups.extend(group(str(e["index"]), [e["xs"]]) for e in events)
    audit_spec = dict(spec, witness=case["witness"], negative=case["nonWitness"], mutate=False, groups=groups)
    path = script.parent / "receipt.json"
    by_name = replay(audit_spec, node, script, engine, path)
    receipt = load(path)
    assert receipt["conditions"] == result["conditions"]
    universe = {f"{c['at']}-{direction}" for c in receipt["conditions"] for direction in (0, 1)}
    assert len(universe) == 2 * len(receipt["conditions"])
    for g in groups:
        item = by_name[g["name"]]
        assert item["n"] == len(g["inputs"]) and not item["rejected"] and not item["failures"]
        assert set(item["branches"]) <= universe

    first, prefix_sites = {}, set()
    hit, prefix_hit = None, None
    stamp, index = result["ready"], 0
    for event in events:
        assert stamp <= event["at"] <= result["lastAt"]
        assert index < event["index"] <= result["runs"]
        stamp, index = event["at"], event["index"]
        single = by_name[str(index)]
        assert event["branches"] == single["branches"]
        assert single["hits"] == ([1] if event["hit"] else [])
        new = set(single["branches"]) - first.keys()
        assert new or event["hit"] and hit is None
        first.update(dict.fromkeys(new, stamp))
        if hit is None and event["hit"]:
            hit = stamp
        if index <= PREFIX:
            assert prefix[index - 1] == event["xs"]
            prefix_sites.update(single["branches"])
            if prefix_hit is None and event["hit"]:
                prefix_hit = index

    batch = by_name["prefix"]
    assert sorted(prefix_sites) == batch["branches"]
    assert prefix_hit == min(batch["hits"], default=None)
    assert sorted(first) == result["branches"] and hit == result["targetAt"]
    standard = by_name["default100"]
    early = [e for e in events if e["index"] <= 100]
    assert sorted({b for e in early for b in e["branches"]}) == standard["branches"]
    assert any(e["hit"] for e in early) == bool(standard["hits"])
    frozen(folder / "receipt.json", receipt)
    return dict(branches=sorted(first), firstTimes=first, hit=hit is not None,
                first=None if hit is None else dict(at=hit, phase="pbt"), denominator=len(universe),
                standardBranches=standard["branches"], standardTarget=bool(standard["hits"]),
                prefixBranches=batch["branches"], prefixTarget=bool(batch["hits"]))


def analyze_one(entry, work, out, node, engine, checks, script, hint):
    job, spec, case, guided = entry
    folder = out / job["label"]
    process = load(folder / "process.json")
    row = dict(label=job["label"], term=job["term"], seed=job["seed"], arm="P", checked=False,
               strict=False, paired=False, hit=None, branches=[], counts={}, wallMs=process["wallMs"])
    assert process["request"] == job["sha256"] and load(folder / "spec.json") == spec
    raw = (folder / "result.json").read_bytes()
    assert sha(raw) == process["result"]
    if process["exit"] != 0:
        return dict(row, error=f"Node exit {process['exit']}")

    result = json.loads(raw)
    assert result["seed"] == job["seed"] and result["budget"] == BUDGET
    assert (result["node"], result["fastCheck"], result["typescript"]) == ("v22.23.1", "4.9.0", "5.9.2")
    assert 0 <= result["ready"] <= result["lastAt"] <= BUDGET
    prefix = result["prefix"]
    assert len(prefix) == PREFIX and result["runs"] >= PREFIX and result["digest"] == digest(prefix)
    other = guided_prefix(work, guided, checks, hint)
    paired = other is not None and len(other) == PREFIX
    if paired:
        assert other == prefix and digest(other) == result["digest"], job["label"]

    scores = audit(result, spec, case, node, engine, script, folder)
    return dict(row, **scores, checked=True, strict=True, paired=paired, prefix=result["digest"],
                counts=dict(pbt=result["runs"]), guidedCount=None if other is None else len(other), stop="DEADLINE")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("root", type=Path)
    parser.add_argument("--stage", choices=("all", "check", "collect", "analyze"), required=True)
    parser.add_argument("--limit", type=int, help="Limit new attempts and skip final analysis")
    args = parser.parse_args()
    base, root = args.base.resolve(), args.root.resolve()
    source, work, out = root / "matched-clients", root / "plain/ten", root / "plain/direct_ten"
    engine = base / "selectors/engine"
    adapter = engine / "arithmetic"
    modules = adapter / "node_modules"
    assert load(modules / "fast-check/package.json")["version"] == "4.9.0"
    assert load(modules / "typescript/package.json")["version"] == "5.9.2"
    jobs, _, node, hint = verify(source, engine)
    with opened(base / "directions/real/usvm-pbt-study.zip") as z:
        entries = list(pairs(z, source, work, jobs, node))
        assert len(entries) == len({(j["term"], j["seed"]) for j, *_ in entries}) == 30
        assert len({j["term"] for j, *_ in entries}) == 10
        program = make_driver(z)
        plan = dict(study=STUDY, jobs=[j for j, *_ in entries], node=node, budget=BUDGET, driver=sha(program),
                    fastCheck=sha((modules / "fast-check/lib/cjs/fast-check.js").read_bytes()),
                    typescript=sha((modules / "typescript/lib/typescript.js").read_bytes()),
                    time="Node performance.now(), including loading, compilation and instrumentation")
        if args.stage == "check":
            print("Verified", len(entries), "paired specifications and source hashes", sha(program))
            return

        frozen(out / "plan.json", plan)
        with checker(z, out) as (checks, script):
            if args.stage in ("collect", "all"):
                driver = script.parent / "direct.cjs"
                driver.write_bytes(program)
                attempts = 0
                for job, spec, _, _ in entries:
                    if (out / "STOP").exists() or (args.limit is not None and attempts >= args.limit):
                        return
                    if collect(job, spec, adapter, out, driver, node):
                        attempts += 1
            if args.stage == "collect" or args.limit is not None:
                return

            rows = [analyze_one(entry, work, out, node, engine, checks, script, hint) for entry in entries]
            verified = [r for r in rows if r["checked"]]
            if len(verified) == len(entries):
                assert sum(r["denominator"] for r in verified) == 744
            frozen(out / "runs.json", rows)
            draws = [r["counts"]["pbt"] for r in verified]
            print("Verified", len(verified), "paired", sum(r["paired"] for r in verified),
                  "draws", sum(draws), "median", median(draws) if draws else None,
                  "hits", sum(r["hit"] for r in verified), "branches", sum(len(r["branches"]) for r in verified))
            if len(verified) != len(entries):
                raise SystemExit(2)


if __name__ == "__main__":
    main()
