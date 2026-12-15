"""Direct comparison on the eight original #785 clients. Both arms use ordinary fast-check."""
import argparse
from pathlib import Path
import json
import shutil
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "real"))
from frozen import archive, original, save, schedule, sha
from extra import original_extra
from run import verify


def read(path):
    return json.loads(path.read_bytes())


def planned(z):
    pairs = [r for r in schedule(z) if r["panel"] == "main" and r["arm"] == "G"]
    assert len(pairs) == len({(r["term"], r["seed"]) for r in pairs}) == 24
    for index, case in enumerate(pairs):
        for order, arm in enumerate("PG" if index % 2 == 0 else "GP", start=1):
            yield dict(case, arm=arm, position=order, label=case["label"][:-1] + arm)


def request_for(z, job, work, node):
    req = original(z, job) if job["arm"] == "G" else original_extra(z, job)
    cfg = req["configuration"]
    assert cfg.pop("inputSampling") == "source-neighbors"
    assert cfg["timeoutMillis"] == 18_000 and cfg["seed"] == job["seed"]
    assert "generator" not in req["property"]
    assert all(d["domain"]["kind"] == "integer" for d in req["property"]["inputs"])
    req.update(sourceRoot=str(work / req["sourceRoot"]), nodeExecutable=node)
    return req


def prepare(base, root, z):
    master = root / "real"
    engine = base / "selectors/engine"
    batch, _, _ = verify(master, engine)
    node = read(Path(batch[0]["request"]))["nodeExecutable"]
    work = root / "plain/eight"
    work.mkdir(parents=True, exist_ok=False)
    for path in ("libraries", "panel", "coords", "node_modules"):
        shutil.copytree(master / path, work / path, symlinks=True)
    for f in ("engine", "build.json"):
        src, dst = root / f, work.parent / f
        if dst.exists():
            if f == "build.json":
                assert src.read_bytes() == dst.read_bytes()
            continue
        if src.is_dir():
            shutil.copytree(src, dst)
        else:
            shutil.copyfile(src, dst)

    jobs = []
    for job in planned(z):
        req = request_for(z, job, work, node)
        path = work / job["label"] / "request.json"
        save(path, req)
        jobs.append(dict(job, campaign=str(path.with_name("campaign.json")), request=str(path),
                         sha256=sha(path.read_bytes())))

    for left, right in zip(jobs[::2], jobs[1::2]):
        a, b = (read(Path(r["request"])) for r in (left, right))
        assert a["property"] == b["property"] and a["sourceRoot"] == b["sourceRoot"]
        assert dict(a["configuration"], numRuns=0) == dict(b["configuration"], numRuns=0)
        assert {a["mode"], b["mode"]} == {"PBT_ONLY", "COVERAGE_FEEDBACK"}

    manifest = work / "jobs.jsonl"
    manifest.write_text("".join(json.dumps(j, sort_keys=True) + "\n" for j in jobs))
    save(work / "pins.json", dict(read(master / "pins.json"), jobs=sha(manifest.read_bytes())))
    assert verify(work, engine)[0] == jobs
    print("Prepared", len(jobs), "requests")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("root", type=Path)
    args = parser.parse_args()
    with archive(args.base / "directions/real/usvm-real-classes-v2.zip") as z:
        prepare(args.base.resolve(), args.root.resolve(), z)
