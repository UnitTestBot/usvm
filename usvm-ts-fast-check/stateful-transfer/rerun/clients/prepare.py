"""Prepare one of the three #714/#741 panels with a common #785 + HINT runtime."""
import argparse
import json
from pathlib import Path
from zipfile import ZipFile

import external
from study import BASE, CLASSES, STUDY, WAVES, adapter_pins, check_request, opened, paired_schedule, save, schedule, sha


def prepare(z, reference, runtime, work, node, *, paired=False, external_deps=None):
    work.mkdir(parents=True, exist_ok=False)
    plan = json.loads(reference.read("plan.json"))
    primary = json.loads(reference.read("combined/jobs.json"))["build"]
    build = json.loads((work.parent / "build.json").read_bytes())
    assert build["base"] == primary and build["default"] == "HINT"
    assert [k for k, v in primary.items() if build["updated"][k] != v] == ["usvm-ts-pbt.jar"]
    libraries = dict(plan["libraries"], **build["updated"])
    for name, digest in libraries.items():
        if name in primary or not name.startswith(("jacodb-", "usvm-")):
            continue
        data = runtime.read("runtime/lib/" + name)
        assert sha(data) == digest, name
        dest = work / "libraries" / name
        dest.parent.mkdir(exist_ok=True)
        dest.write_bytes(data)

    adapters = {}
    for wave in WAVES:
        pins = adapter_pins(z, wave)
        assert len(pins) == 33
        for name in [*pins, "package.json", "package-lock.json"]:
            data = runtime.read(f"runtime/{wave}/{name}")
            if name in pins:
                assert sha(data) == pins[name], name
            else:
                pins[name] = sha(data)
            path = work / "adapters" / wave / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        adapters[wave] = pins

    source_archive, source_base = z, BASE
    identities = dict(study=STUDY, classes=CLASSES, libraries=libraries, adapters=adapters, frontend=plan["frontend"])
    if external_deps:
        source_archive, source_base = external.archive(z), ""
        extra = external.dependencies(source_archive, external_deps, work)
        identities.update(experiment="external", external=external.ARCHIVE, imports=extra)
        requests, expected = external.schedule(source_archive), 35
    elif paired:
        identities["experiment"] = "paired"
        requests, expected = paired_schedule(z), 120
    else:
        requests, expected = schedule(z), 240

    jobs = []
    for job, original in requests:
        root = original["sourceRoot"]
        for pin in original["configuration"]["inputExportRequest"]["sources"]:
            relative = root + "/" + pin["module"]
            target = work / relative
            if not target.exists():
                data = source_archive.read(source_base + relative)
                assert sha(data) == pin["sha256"]
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)

        request = dict(original, sourceRoot=str(work / root), nodeExecutable=node)
        check_request(work, job, original, request)
        path = work / job["label"] / "request.json"
        save(path, request)
        jobs.append(dict(job, sha256=sha(path.read_bytes())))
    assert len(jobs) == len({j["label"] for j in jobs}) == expected
    manifest = work / "jobs.jsonl"
    with manifest.open("x") as out:
        for job in jobs:
            print(json.dumps(job, sort_keys=True), file=out)
    identities["jobs"] = sha(manifest.read_bytes())
    save(work / "pins.json", identities)
    return len(jobs)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("study", type=Path, help="usvm-pbt-study.zip")
    parser.add_argument("runtime", type=Path, help="usvm-pbt-runtime.zip")
    parser.add_argument("work", type=Path, help="Fresh clients directory next to build.json and engine/")
    parser.add_argument("--classes", type=Path, help="usvm-real-classes-v2.zip, by default next to study archive")
    parser.add_argument("--node", default="node")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--paired", action="store_true", help="Separate same-seed P/G experiment")
    group.add_argument("--external-deps", type=Path, help="Run #741 with local package archives and npm cache")
    args = parser.parse_args()
    classes = args.classes or args.study.with_name("usvm-real-classes-v2.zip")
    with opened(args.study) as z, opened(classes, CLASSES) as reference, ZipFile(args.runtime) as runtime:
        count = prepare(z, reference, runtime, args.work.resolve(), args.node, paired=args.paired,
                        external_deps=args.external_deps)
    print("Prepared", count, "jobs in", args.work)
