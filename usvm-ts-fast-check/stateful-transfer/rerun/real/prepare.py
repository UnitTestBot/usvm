"""Prepare 45 paired CLI requests in a new directory, without starting any campaign."""
import argparse
import json
from pathlib import Path
from zipfile import ZipFile

from frozen import ARCHIVE, archive, check_request, libraries, original, read, save, schedule, sha, unpack


def prepare(z, work, node, deps, runtime=None):
    work.mkdir(parents=True, exist_ok=False)
    unpack(z, deps, work, "shallowequal")
    if runtime:
        # Preserve the specific JacoDB and support libraries from the original classpath.
        primary = read(z, "combined/jobs.json")["build"]
        with ZipFile(runtime) as historical:
            for name, checksum in libraries(z).items():
                if name in primary or not name.startswith(("jacodb-", "usvm-")):
                    continue
                data = historical.read("runtime/lib/" + name)
                assert sha(data) == checksum
                (work / "libraries").mkdir(exist_ok=True)
                (work / "libraries" / name).write_bytes(data)

    jobs = []
    for job in schedule(z):
        request = original(z, job)
        source = request["sourceRoot"]
        for entry in request["configuration"]["inputExportRequest"]["sources"]:
            filename = f"{source}/{entry['module']}"
            dest = work / filename
            if not dest.exists():
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(z.read(filename))
        request.update(sourceRoot=str(work / source), nodeExecutable=node)
        check_request(z, job, request)

        folder = work / job["label"]
        path = folder / "request.json"
        save(path, request)
        jobs.append(dict(job, request=str(path), campaign=str(folder / "campaign.json"),
                         sha256=sha(path.read_bytes())))

    manifest = work / "jobs.jsonl"
    with manifest.open("x", encoding="utf-8") as out:
        for job in jobs:
            print(json.dumps(job, sort_keys=True), file=out)
    plan = read(z, "plan.json")
    save(work / "pins.json", dict(archive=ARCHIVE, jobs=sha(manifest.read_bytes()), adapter=plan["adapter"],
                                  frontend=plan["frontend"], libraries=libraries(z)))
    return jobs


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--node", default="node", help="Pinned Node 22.23.1 command")
    parser.add_argument("--deps", type=Path, required=True, help="Directory containing shallowequal-1.1.0.tgz")
    parser.add_argument("--libraries", type=Path, help="usvm-pbt-runtime.zip with the pinned support JARs")
    args = parser.parse_args()

    with archive(args.archive) as z:
        jobs = prepare(z, args.work.resolve(), args.node, args.deps, args.libraries)
    print(f"Prepared {len(jobs)} jobs, {len(jobs)//2} pairs in {args.work}")
