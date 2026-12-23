"""Prepare P and H independently from the S/G requests, using the same pinned runtime."""
import argparse
import json
from pathlib import Path

from frozen import ARCHIVE, archive, libraries, original, read, save, schedule, sha, unpack


def original_extra(z, job):
    label = job["label"]
    assert label == "{panel}/{term}/{i}-{arm}".format(**job)
    baseline = original(z, dict(job, label=label[:-1] + "G"))
    if job["arm"] == "H":
        request = read(z, "compare/guidance/" + label[:-1] + "G/request.json")
        assert request == dict(baseline, prioritizeNativeReplay=False, skipKnownPbtInputs=False)
    else:
        assert job["arm"] == "P"
        request = read(z, "runs/" + label + "/request.json")
        assert request["mode"] == "PBT_ONLY" and request["completedInputLimit"] == 0
        assert request["configuration"] == dict(baseline["configuration"], numRuns=1_000_000)
        for field in ("sourceRoot", "property", "nodeExecutable"):
            assert request[field] == baseline[field]
    assert request["configuration"]["timeoutMillis"] == 18000
    assert request["configuration"]["seed"] == job["seed"]
    return request


def jobs_extra(z):
    for cell in schedule(z):
        arm = {"S": "P", "G": "H"}[cell["arm"]]
        yield dict(cell, arm=arm, label=cell["label"][:-1] + arm)


def verify_request(z, job, work, request):
    expected = original_extra(z, job)
    source = expected["sourceRoot"]
    assert request == dict(expected, sourceRoot=request["sourceRoot"], nodeExecutable=request["nodeExecutable"])
    assert Path(request["sourceRoot"]).as_posix().endswith("/" + source)
    for entry in request["configuration"]["inputExportRequest"]["sources"]:
        assert sha((work / source / entry["module"]).read_bytes()) == entry["sha256"]


def prepare(z, primary, work, deps):
    pins = json.loads((primary / "pins.json").read_bytes())
    plan = read(z, "plan.json")
    assert primary.parent == work.parent
    assert pins["archive"] == ARCHIVE and pins["libraries"] == libraries(z)
    assert pins["adapter"] == plan["adapter"] and pins["frontend"] == plan["frontend"]
    manifest = (primary / "jobs.jsonl").read_bytes()
    assert sha(manifest) == pins["jobs"]
    base_jobs = [json.loads(line) for line in manifest.splitlines()]
    assert len(base_jobs) == 90
    work.mkdir(parents=True, exist_ok=False)
    unpack(z, deps, work, "shallowequal")
    for src in sorted((primary / "libraries").glob("*.jar")):
        data = src.read_bytes()
        assert sha(data) == pins["libraries"][src.name]
        (work / "libraries").mkdir(exist_ok=True)
        (work / "libraries" / src.name).write_bytes(data)

    jobs = []
    for job, base, cell in zip(jobs_extra(z), base_jobs, schedule(z)):
        assert base["label"] == cell["label"]
        raw = (primary / base["label"] / "request.json").read_bytes()
        assert sha(raw) == base["sha256"]
        sibling = json.loads(raw)
        request = original_extra(z, job)
        source = request["sourceRoot"]
        for entry in request["configuration"]["inputExportRequest"]["sources"]:
            file = work / source / entry["module"]
            if not file.exists():
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_bytes(z.read(f"{source}/{entry['module']}"))
        request.update(sourceRoot=str(work / source), nodeExecutable=sibling["nodeExecutable"])
        verify_request(z, job, work, request)

        folder = work / job["label"]
        path = folder / "request.json"
        save(path, request)
        jobs.append(dict(job, request=str(path), campaign=str(folder / "campaign.json"),
                         sha256=sha(path.read_bytes())))

    target = work / "jobs.jsonl"
    with target.open("x", encoding="utf-8") as out:
        for job in jobs:
            print(json.dumps(job, sort_keys=True), file=out)
    save(work / "pins.json", dict(pins, jobs=sha(target.read_bytes()), primaryJobs=pins["jobs"]))
    return jobs


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("primary", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--deps", required=True, type=Path)
    args = parser.parse_args()
    with archive(args.archive) as z:
        jobs = prepare(z, args.primary.resolve(), args.work.resolve(), args.deps)
    print(f"Prepared {len(jobs)} P/H requests for {len(jobs)//2} cases in {args.work}")
