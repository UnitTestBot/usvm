"""File formats and hashes for the matched S/G repeat from #785."""
import base64
import hashlib
import io
import json
import tarfile
from pathlib import Path
from zipfile import ZipFile

ARCHIVE = "480c50475a25d613bdf40c0a270ddf56e2dc49f1a2109c852aa61b371406e685"
PANELS = {"main": 24, "interior": 21}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def archive(path):
    data = path.read_bytes()
    if not __debug__ or sha(data) != ARCHIVE:
        raise ValueError("Use the original usvm-real-classes-v2.zip and Python without -O")
    return ZipFile(io.BytesIO(data))


def read(z, name):
    return json.loads(z.read(name))


def save(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="utf-8") as out:
        json.dump(data, out, indent=2, sort_keys=True, allow_nan=False)
        out.write("\n")


def unpack(z, deps, root, package):
    is_ts = package == "typescript"
    lock = "ts/package-lock.json" if is_ts else "package-lock.json"
    pin = read(z, lock)["packages"]["node_modules/" + package]
    data = (deps / f"{package}-{pin['version']}.tgz").read_bytes()
    assert pin["integrity"] == "sha512-" + base64.b64encode(hashlib.sha512(data).digest()).decode()

    destination = root / "node_modules" / package
    destination.mkdir(parents=True)
    with tarfile.open(mode="r:gz", fileobj=io.BytesIO(data)) as tar:
        if is_ts:
            (destination / "index.js").write_bytes(tar.extractfile("package/lib/typescript.js").read())
        else:
            for name in ["index.js", "package.json", "LICENSE"]:
                (destination / name).write_bytes(tar.extractfile("package/" + name).read())


def schedule(z):
    jobs = read(z, "combined/jobs.json")["jobs"]
    assert len(jobs) == len({job["label"] for job in jobs}) == 90
    for job in jobs:
        assert job["label"] == "{panel}/{term}/{i}-{arm}".format(**job)
        assert job["adapter"] == "arithmetic" and job["arm"] in {"S", "G"}
    return jobs


def original(z, job):
    return read(z, f"compare/combined/{job['label']}/request.json")


def check_request(z, job, request, *, work=None):
    old = original(z, job)
    assert request == dict(old, sourceRoot=request["sourceRoot"], nodeExecutable=request["nodeExecutable"])
    sources = request["configuration"]["inputExportRequest"]["sources"]
    root = Path(request["sourceRoot"])
    if work is not None:
        assert root.as_posix().endswith("/" + old["sourceRoot"])
        root = work / old["sourceRoot"]
    for item in sources:
        assert sha((root / item["module"]).read_bytes()) == item["sha256"]


def libraries(z):
    return {**read(z, "plan.json")["libraries"], **read(z, "combined/jobs.json")["build"]}
