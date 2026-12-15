"""Direct 18 s Node fast-check sensitivity study on the main eight clients."""
import argparse
import json
from pathlib import Path
import subprocess
import time
from statistics import median

from eight import planned, read, request_for
from evidence import tools
from frozen import archive, save, sha


BUDGET = 18000
HERE = Path(__file__).resolve().parent


def jobs(z, work):
    source = work / "jobs.jsonl"
    assert sha(source.read_bytes()) == read(work / "pins.json")["jobs"]
    originals = {r["label"]: r for r in planned(z)}
    entries = [json.loads(line) for line in source.read_bytes().splitlines()]
    assert [j["label"] for j in entries] == list(originals)
    for job in entries:
        path = work / job["label"] / "request.json"
        assert all(job[k] == v for k, v in originals[job["label"]].items() if k != "sha256")
        assert path == Path(job["request"])
        assert sha(path.read_bytes()) == job["sha256"]
        request = read(path)
        assert request == request_for(z, job, work, request["nodeExecutable"])
        assert "inputSampling" not in request["configuration"]
        assert all(item["domain"]["kind"] == "integer" for item in request["property"]["inputs"])
        for source_pin in request["configuration"]["inputExportRequest"]["sources"]:
            file = Path(request["sourceRoot"]) / source_pin["module"]
            assert sha(file.read_bytes()) == source_pin["sha256"]
        if job["arm"] == "P":
            yield job


def frozen(path, data):
    if path.exists():
        assert read(path) == data, path
    else:
        save(path, data)


def make_driver(z):
    prelude, sep, _ = z.read("guarded.cjs").partition(b"function fresh() {")
    assert sep and b"function instantiate(subject)" in prelude and b"ts.isIfStatement" in prelude
    return prelude + b"\n" + (HERE / "fast.cjs").read_bytes()


def specification(inputs, job):
    _, prop, spec = inputs.client("main", job["term"])
    request = read(Path(job["request"]))
    assert prop["predicate"] == request["property"]["predicate"]
    assert spec["domains"] == [x["domain"] for x in request["property"]["inputs"]]
    pins = request["configuration"]["inputExportRequest"]["sources"]
    assert spec["pins"] == {item["module"]: item["sha256"] for item in pins}
    # The measured process sees neither positive examples nor model answers.
    public = {k: spec[k] for k in ("target", "pins", "domains", "method")}
    return dict(public, root=request["sourceRoot"], seed=job["seed"], budget=BUDGET)


def collect(job, inputs, adapter, out, driver, node):
    folder = out / job["label"]
    record = folder / "process.json"
    raw = folder / "result.json"
    frozen(folder / "spec.json", specification(inputs, job))
    if record.exists():
        assert read(record)["request"] == job["sha256"]
        return
    command = [node, str(driver), str(inputs.root), str(folder / "spec.json"), str(adapter)]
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


def guided_prefix(work, job, inputs):
    folder = work / (job["label"][:-1] + "G")
    process = read(folder / "process.json")
    assert process["sha256"] == sha((folder / "request.json").read_bytes())
    if not process.get("campaignSha256"):
        return None
    body = (folder / "campaign.json").read_bytes()
    assert sha(body) == process["campaignSha256"]
    campaign = json.loads(body)
    inputs.verify_campaign_identity(read(folder / "request.json"), campaign)
    streams, _, _ = inputs.admitted(campaign, BUDGET)
    return [r["xs"] for r in streams["pbt"]]


def analyze_one(job, inputs, paths, work, out):
    term = job["term"]
    folder = out / job["label"]
    process = read(folder / "process.json")
    row = dict(label=job["label"], term=term, seed=job["seed"], arm="P", checked=False,
               strict=False, hit=None, branches=[], counts={}, wallMs=process["wallMs"])
    assert process["request"] == job["sha256"]
    assert read(folder / "spec.json") == specification(inputs, job)
    raw = (folder / "result.json").read_bytes()
    assert sha(raw) == process["result"]
    if process["exit"] != 0:
        return dict(row, error=f"Node exit {process['exit']}")

    result = json.loads(raw)
    assert result["seed"] == job["seed"] and result["budget"] == BUDGET
    assert 0 <= result["ready"] <= result["lastAt"] <= BUDGET
    prefix = result["prefix"]
    assert len(prefix) == 160 and result["runs"] >= 160
    assert result["digest"] == inputs.digest(prefix)
    guided = guided_prefix(work, job, inputs)
    paired = guided is not None and len(guided) == 160
    if paired:
        assert inputs.digest(guided) == result["digest"] and prefix == guided

    _, _, spec = inputs.client("main", term)
    spec["mutate"] = False
    groups = [inputs.group("prefix", prefix), inputs.group("default100", prefix[:100])]
    seen, first, hit = set(), {}, None
    stamp, index = result["ready"], 0
    for event in result["discoveries"]:
        assert stamp <= event["at"] <= result["lastAt"]
        assert index < event["index"] <= result["runs"]
        stamp, index = event["at"], event["index"]
        xs = event["xs"]
        if index <= 160:
            assert xs == prefix[index - 1]
        branches = paths.branches(term, [xs], result["conditions"])
        assert sorted(branches) == event["branches"] and event["hit"] == inputs.hit(term, xs)
        assert branches - seen or event["hit"] and hit is None
        for edge in branches - seen:
            first[edge] = stamp
        seen.update(branches)
        if event["hit"] and hit is None:
            hit = stamp
        groups.append(inputs.group(str(index), [xs]))
    assert sorted(seen) == result["branches"] and hit == result["targetAt"]

    receipt = inputs.native(spec, groups, inputs.root)
    inputs.confirm(term, groups, receipt)
    assert receipt["conditions"] == result["conditions"]
    for group, item in zip(groups, receipt["groups"]):
        assert not item["rejected"] and not item["failures"]
        xs = [e["xs"] for e in group["inputs"]]
        assert sorted(paths.branches(term, xs, receipt["conditions"])) == item["branches"]
        assert item["hits"] == [i for i, x in enumerate(xs, start=1) if inputs.hit(term, x)]
    for n, item in zip((160, 100), receipt["groups"]):
        events = [e for e in result["discoveries"] if e["index"] <= n]
        assert sorted({b for e in events for b in e["branches"]}) == item["branches"]
        assert any(e["hit"] for e in events) == bool(item["hits"])
    frozen(folder / "receipt.json", receipt)
    return dict(row, checked=True, strict=True, branches=sorted(seen), firstTimes=first, hit=hit is not None,
                first=None if hit is None else dict(at=hit, phase="pbt"), counts=dict(pbt=result["runs"]),
                prefix=result["digest"], paired=paired, guidedCount=None if guided is None else len(guided),
                standardBranches=receipt["groups"][1]["branches"], standardTarget=bool(receipt["groups"][1]["hits"]),
                prefixBranches=receipt["groups"][0]["branches"], prefixTarget=bool(receipt["groups"][0]["hits"]),
                denominator=2*len(receipt["conditions"]), stop="DEADLINE")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("root", type=Path)
    parser.add_argument("--stage", choices=["all", "check", "collect", "analyze"], default="all")
    parser.add_argument("--limit", type=int, help="Run only the first N cases and skip final analysis")
    args = parser.parse_args()
    base, root = args.base.resolve(), args.root.resolve()
    work = root / "plain/eight"
    out = root / "plain/fast"
    adapter = base / "selectors/engine/arithmetic"
    package = adapter / "node_modules/fast-check"
    assert read(package / "package.json")["version"] == "4.9.0"
    with archive(base / "directions/real/usvm-real-classes-v2.zip") as z:
        entries = list(jobs(z, work))
        assert len(entries) == len({(j["term"], j["seed"]) for j in entries}) == 24
        node = read(Path(entries[0]["request"]))["nodeExecutable"]
        program = make_driver(z)
        if args.stage == "check":
            print("Verified", len(entries), "requests and source hashes", sha(program))
            return
        out.mkdir(exist_ok=True)
        plan = dict(jobs=entries, node=node, budget=BUDGET, driver=sha(program),
                    fastCheck=sha((package / "lib/cjs/fast-check.js").read_bytes()),
                    time="Node performance.now(), including loading, compilation and instrumentation")
        frozen(out / "plan.json", plan)
        with tools(z, out, base / "selector-audit", node) as (inputs, paths):
            if args.stage in ("collect", "all"):
                driver = inputs.root / "direct.cjs"
                driver.write_bytes(program)
                for entry in entries[:args.limit]:
                    collect(entry, inputs, adapter, out, driver, node)
            if args.stage == "collect" or args.limit is not None:
                return
            rows = [analyze_one(job, inputs, paths, work, out) for job in entries]
            frozen(out / "runs.json", rows)
            checked = [r for r in rows if r["checked"]]
            draws = [r["counts"]["pbt"] for r in checked]
            print("Verified", len(checked), "paired", sum(r["paired"] for r in checked),
                  "draws", sum(draws), "median", median(draws) if draws else None,
                  "hits", sum(r["hit"] for r in checked), "branches", sum(len(r["branches"]) for r in checked))
            if len(checked) != len(entries):
                raise SystemExit(2)


if __name__ == "__main__":
    main()
