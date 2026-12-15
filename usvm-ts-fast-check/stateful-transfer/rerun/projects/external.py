"""Prepare the four #741 clients outside the existing ShieldBattery sample."""
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import tarfile
from zipfile import ZipFile


STUDY = "f4c5052acb3b5c6406fa366066617ac1f806bd47bb101ce163d7abca1b2b5db6"
EXTERNAL = "35316e97ae8e4ae2547e9fb8f215b69b22e77400de7e18b93e2c646971c8e841"
NOTES = {
    "clamp": "Every admissible width is nonnegative. All inputs reach the return statement, so no negative example exists.",
    "binary-search": "The caller encodes integers as four-digit names. The upstream demonstration uses debug at module load.",
    "priority-queue": "The caller enqueues three distinct integers and checks each removal against the remaining maximum.",
    "levenshtein": "Each integer encodes a nonempty string of up to eight letters. The caller checks a reference distance.",
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def read(z, name):
    return json.loads(z.read(name))


def archive(path):
    if not __debug__:
        raise ValueError("Run without -O")
    data = path.read_bytes()
    assert sha(data) == STUDY, "Unexpected #714 archive"
    with ZipFile(io.BytesIO(data)) as study:
        nested = study.read("usvm-pbt-external.zip")
    assert sha(nested) == EXTERNAL, "Unexpected #741 archive"
    return ZipFile(io.BytesIO(nested))


def write(path, contents):
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.exists():
        assert path.read_bytes() == contents, path
    else:
        with path.open("xb") as stream:
            stream.write(contents)


def upstream(item, name, contents):
    pin = item["files"][name]
    assert sha(contents) == pin["sha256"]
    blob = f"blob {len(contents)}\0".encode() + contents
    assert hashlib.sha1(blob).hexdigest() == pin["gitBlob"]


def case_for(z, item):
    term = item["term"]
    root = f"subjects/{term}"
    request = z.read(f"runs/{term}/source-G/request.json")
    assert sha(request) == read(z, "request-hashes.json")[term + "/source-G"]
    req = json.loads(request)
    cfg, prop = req["configuration"], req["property"]
    assert req["sourceRoot"] == root + "/source" and cfg["numRuns"] == 160
    assert prop == read(z, root + "/property.json") and not prop.get("generator") and not prop.get("precondition")
    domains = [arg["domain"] for arg in prop["inputs"]]
    assert all(d["kind"] == "integer" and d["min"] <= d["max"] for d in domains)

    pins = read(z, root + "/sources.json")
    assert pins == {p["module"]: p["sha256"] for p in cfg["inputExportRequest"]["sources"]}
    assert set(pins) == set(item["sources"]) | {prop["predicate"]["module"]}
    files = {}
    for name, digest in pins.items():
        assert not Path(name).is_absolute() and ".." not in Path(name).parts
        contents = z.read(f"{root}/source/{name}")
        assert sha(contents) == digest
        if name in item["sources"]:
            upstream(item, name, contents)
        files["source/" + name] = contents
    license_name, = [name for name in item["files"] if name.lower() in ("license", "license.md")]
    files["LICENSE"] = z.read(root + "/LICENSE.upstream")
    upstream(item, license_name, files["LICENSE"])

    module, line, text, witness, negative = read(z, "targets.json")[term]
    target = read(z, "positions.json")[term]
    assert module in item["sources"] and (target["module"], target["line"], target["text"]) == (module, line, text)
    # TypeScript offsets count UTF-16 code units, including the BOM in clamp.
    source = files["source/" + module].decode("utf-8").encode("utf-16-le")
    start, end = target["start"] * 2, target["end"] * 2
    assert source[start:end].decode("utf-16-le") == text
    assert source[:start].decode("utf-16-le").count("\n") + 1 == line
    receipt = read(z, f"receipts/{term}.json")
    assert receipt["target"] == target and receipt["text"] == text and receipt["positive"]["hit"]
    assert (negative is None) == (term == "clamp")
    for xs in [witness] if negative is None else [witness, negative]:
        assert len(xs) == len(domains)
        assert all(type(x) is int and d["min"] <= x <= d["max"] for x, d in zip(xs, domains))

    case = dict(term=term, project=item["project"], revision=item["revision"], property=prop, pins=pins,
                target=target, witness=witness, negative=negative, note=NOTES[term], kind="module")
    files["case.json"] = (json.dumps(case, indent=2, ensure_ascii=False) + "\n").encode()
    return case, files


def prepare(archive_path, dest):
    """Copy pinned modules and callers unchanged. Generator choices stay outside the property."""
    with archive(archive_path) as z:
        sums = [line.split("  ", 1) for line in z.read("SHA256SUMS").decode().splitlines()]
        assert {name for _, name in sums} == set(z.namelist()) - {"SHA256SUMS"}
        assert all(sha(z.read(name)) == digest for digest, name in sums)
        selected = {item["term"]: item for item in read(z, "selection/selection.json")}
        omitted = selected.pop("interval-tree")
        assert omitted["project"] == "ShieldBattery/node-interval-tree"
        assert selected.keys() == NOTES.keys() and all(item["status"] == "included" for item in selected.values())
        cases = [case_for(z, selected[term]) for term in NOTES]

    for case, files in cases:
        for name, contents in files.items():
            write(dest / case["term"] / name, contents)
    return [case for case, _ in cases]


def dependencies(archive_path, dest):
    """Install debug and ms from the local npm cache at a common ancestor of guarded.cjs and binary-search."""
    with archive(archive_path) as z:
        packages = read(z, "package-lock.json")["packages"]
    cache = Path(os.environ.get("npm_config_cache", Path.home() / ".npm")) / "_cacache/content-v2/sha512"
    pins = {}
    for name in ("debug", "ms"):
        entry = packages["node_modules/" + name]
        digest = base64.b64decode(entry["integrity"].removeprefix("sha512-")).hex()
        data = (cache / digest[:2] / digest[2:4] / digest[4:]).read_bytes()
        assert hashlib.sha512(data).hexdigest() == digest
        with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as package:
            for member in package:
                if not member.isfile():
                    continue
                file = Path(member.name).relative_to("package")
                assert not file.is_absolute() and ".." not in file.parts
                path = Path("node_modules") / name / file
                contents = package.extractfile(member).read()
                write(dest / path, contents)
                pins[path.as_posix()] = sha(contents)
    return pins
