"""Portable direct fast-check controls. Recompute all metrics from Node events and native receipts."""
import hashlib
import json
from pathlib import Path
import struct


PANELS = {"eight": ("fast", 8, 348), "ten": ("direct_ten", 10, 248)}
BUDGET = 18000


def sha(data):
    return hashlib.sha256(data).hexdigest()


def read(path):
    return json.loads(path.read_bytes())


def encoded(data):
    return (json.dumps(data, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n").encode()


def score(evidence):
    panel, term, seed = (evidence[k] for k in ("panel", "term", "seed"))
    process, raw, receipt = (evidence[k] for k in ("process", "result", "receipt"))
    assert process["exit"] == 0 and process["request"] == evidence["requestSha256"]
    assert process["result"] == sha(encoded(raw)), "Changed direct Node output"
    assert raw["seed"] == seed and raw["budget"] == BUDGET
    assert raw["node"] == receipt["node"] == "v22.23.1" and raw["fastCheck"] == "4.9.0"
    assert raw["typescript"] == receipt["typescript"] == "5.9.2"
    assert 0 <= raw["ready"] <= raw["lastAt"] <= BUDGET and raw["finish"] >= raw["lastAt"]
    assert receipt["target"]["text"] == receipt["text"] and receipt["target"]["module"] in evidence["pins"]
    assert receipt["positive"]["hit"] and receipt["positive"]["outcome"] == "HOLDS" and not receipt["mutations"]
    assert receipt["conditions"] == raw["conditions"]
    universe = {f"{c['at']}-{d}" for c in raw["conditions"] for d in (0, 1)}
    assert len(universe) == 2 * len(raw["conditions"])

    prefix, events = raw["prefix"], raw["discoveries"]
    assert len(prefix) == 160 <= raw["runs"]
    domains = evidence["domains"]
    for xs in prefix + [e["xs"] for e in events]:
        assert len(xs) == len(domains)
        assert all(d["kind"] == "integer" and type(x) is int and d["min"] <= x <= d["max"]
                   for x, d in zip(xs, domains))
    assert sha(b"".join(struct.pack(">d", x) for xs in prefix for x in xs)) == raw["digest"]
    groups = receipt["groups"]
    assert len(groups) == 2 + len(events)
    assert all(not g["failures"] and not g["rejected"] for g in groups)

    first, target = {}, None
    index, stamp = 0, raw["ready"]
    for event, group in zip(events, groups[2:]):
        assert index < event["index"] <= raw["runs"] and stamp <= event["at"] <= raw["lastAt"]
        index, stamp = event["index"], event["at"]
        if index <= len(prefix):
            assert prefix[index - 1] == event["xs"]
        assert group["name"] == str(index) and group["n"] == 1
        assert group["branches"] == event["branches"] and group["hits"] == ([1] if event["hit"] else [])
        fresh = set(group["branches"]) - first.keys()
        assert fresh or (group["hits"] and target is None)
        first.update(dict.fromkeys(fresh, stamp))
        if target is None and group["hits"]:
            target = event
    assert first.keys() <= universe and sorted(first) == raw["branches"]
    target_ms = target["at"] if target else None
    assert raw["targetAt"] == target_ms

    # A discovery log need not contain repeat hits. The independent receipt records every prefix hit.
    batch, standard = groups[:2]
    for item, name, size in ((batch, "prefix", 160), (standard, "default100", 100)):
        assert item["name"] == name and item["n"] == size
        assert item["hits"] == sorted({i for i in batch["hits"] if 1 <= i <= size})
        early = [e for e in events if e["index"] <= size]
        assert sorted({edge for e in early for edge in e["branches"]}) == item["branches"]
        assert min(item["hits"], default=None) == next((e["index"] for e in early if e["hit"]), None)
        assert all(e["hit"] == (e["index"] in item["hits"]) for e in early)
    return dict(panel=panel, term=term, seed=seed, arm="P", checked=True, strict=True,
                denominator=len(universe), branches=sorted(first), firstTimes=first, hit=target is not None,
                targetMs=target_ms, targetInput=target["xs"] if target else None,
                targetIndex=target["index"] if target else None, confirmedViolation=False,
                prefix=raw["digest"], prefixBranches=batch["branches"], prefixTarget=bool(batch["hits"]),
                standard100Branches=standard["branches"], standard100Target=bool(standard["hits"]),
                count=raw["runs"], wallMs=process.get("wallMs"))


def verify(row, run, previous):
    first = dict(phase="pbt", at=row["targetMs"]) if row["hit"] else None
    for prior in (run, previous):
        for key in ("checked", "hit", "branches", "prefix", "prefixBranches", "prefixTarget"):
            assert prior[key] == row[key], key
        assert prior["first"] == first and prior["counts"]["pbt"] == row["count"]
        assert prior.get("strict", True) and not prior.get("confirmedViolation")
    for key in ("firstTimes", "denominator", "wallMs"):
        assert run[key] == row[key], key
    for suffix in ("Branches", "Target"):
        key = "standard100" + suffix
        assert row[key] == previous[key] == run["standard" + suffix]


def prepare(plain, batch, out):
    """Cross-check both archived analyses before writing portable, path-free evidence."""
    if not __debug__:
        raise ValueError("Run without -O")
    files, sources = {}, {}
    for panel, (directory, size, total) in PANELS.items():
        saved = plain / directory
        plan = read(saved / "plan.json")
        assert plan["budget"] == BUDGET and len(plan["jobs"]) == 3 * size
        runs = {r["label"]: r for r in read(saved / "runs.json")}
        assert len(runs) == len(plan["jobs"])
        seeds = sorted({j["seed"] for j in plan["jobs"]})
        reports = {}
        sources[panel] = dict(driver=plan["driver"], fastCheck=plan["fastCheck"], time=plan["time"], reports={})
        for seed in seeds:
            data = (batch / "campaigns" / f"{panel}_{seed}" / "outcomes.json").read_bytes()
            report = reports[seed] = json.loads(data)
            assert report["seed"] == seed and report["scheduled"] == len(report["rows"]) == size
            assert sum(report["denominators"].values()) == total
            sources[panel]["reports"][seed] = sha(data)

        for job in plan["jobs"]:
            label, term, seed = job["label"], job["term"], job["seed"]
            folder, run, report = saved / label, runs[label], reports[seed]
            assert job["arm"] == run["arm"] == "P" and run["term"] == term and run["seed"] == seed
            request = (plain / panel / label / "request.json").read_bytes()
            assert sha(request) == job["sha256"]
            req = json.loads(request)
            cfg, prop = req["configuration"], req["property"]
            assert req["mode"] == "PBT_ONLY" and cfg["seed"] == seed and cfg["timeoutMillis"] == BUDGET
            assert "inputSampling" not in cfg and not prop.get("generator") and not prop.get("precondition")
            pins = {s["module"]: s["sha256"] for s in cfg["inputExportRequest"]["sources"]}
            for module, digest in pins.items():
                assert sha((Path(req["sourceRoot"]) / module).read_bytes()) == digest
            receipt = read(folder / "receipt.json")
            domains = [p["domain"] for p in prop["inputs"]]
            spec = dict(root=req["sourceRoot"], pins=pins, domains=domains, method=prop["predicate"],
                        seed=seed, budget=BUDGET, target=receipt["target"])
            assert read(folder / "spec.json") == spec
            proof = dict(panel=panel, term=term, seed=seed, requestSha256=job["sha256"], pins=pins, domains=domains,
                         process=read(folder / "process.json"), result=read(folder / "result.json"), receipt=receipt)
            row = score(proof)
            verify(row, run, report["rows"][term]["P"])
            assert row["denominator"] == report["denominators"][term]
            name = f"{panel}/{term}/{seed}.json"
            assert name not in files and Path(term).name == term and term != ".."
            files[name] = encoded(proof)

    out.mkdir(parents=True, exist_ok=True)
    for name, data in files.items():
        path = out / name
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("xb") as stream:
            stream.write(data)
    manifest = dict(sources=sources, files={name: sha(data) for name, data in sorted(files.items())})
    with (out / "manifest.json").open("xb") as stream:
        stream.write(encoded(manifest))
    return rows(out)


def rows(out):
    """Reconstruct results using the exported controls alone, with no dependency on the original host."""
    if not __debug__:
        raise ValueError("Run without -O")
    manifest = read(out / "manifest.json")
    results = []
    for name, digest in sorted(manifest["files"].items()):
        assert not Path(name).is_absolute() and ".." not in Path(name).parts
        raw = (out / name).read_bytes()
        assert sha(raw) == digest, name
        row = score(json.loads(raw))
        assert name == f"{row['panel']}/{row['term']}/{row['seed']}.json"
        results.append(row)
    for panel, (_, size, total) in PANELS.items():
        sample = [r for r in results if r["panel"] == panel]
        seeds = {r["seed"] for r in sample}
        terms = {r["term"] for r in sample}
        assert len(seeds) == 3 and len(terms) == size and len(sample) == size * len(seeds)
        assert all(sum(r["denominator"] for r in sample if r["seed"] == seed) == total for seed in seeds)
    assert len(results) == 54
    return results
