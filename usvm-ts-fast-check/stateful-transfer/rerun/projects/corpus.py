"""Export the five pinned local TypeScript collections. No npm installation or module loading."""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
from tempfile import TemporaryDirectory


# Keep the pinned metadata layout while allowing the two datasets to live outside the checkout.
DATA_ROOT = Path(os.environ.get("STUDY_DATA_ROOT", Path(__file__).resolve().parents[4])).resolve()
PAPER = DATA_ROOT / "isp-ras-2026-paper"
TRANSFER = PAPER / "transfer-20261214"
ACQUISITIONS = {
    "transfer": "d87f354d4f8a6b9f91570810da4f4b603ae2ca256fe07571c71b5469c612b1ea",
    "external-selection": "2fa79f6112dddda73576d3b0291975ab0c53c0c5b9a6e318ad7592cb959a7817",
    "confirmation": "443a42c08315d483d837684835263d6a27d359062591d262dab329ae99b41d35",
    "confirmation-classes": "73f66c49c3636410c7b5487b17453c4f26a81cee7c306033e18cf9ffa72bad4a",
    "hard-packages": "2b0059491dd403e1566fecd1bfc22b33cad57236061597fdde4c975f23586830",
}
TRANSFER_PINS = {
    "manifest-1.json": "f8f77f1b4eaa856189f7cda8da6244291b84a0f7b4cdb52584cfbaf1b091a8c8",
    "manifest-2.json": "dfae5a058d1db24e161cece20a35db310239ea541bf8876fd931fa1f6adef8a6",
}
REPOSITORIES = "674b58a82c0b1b44f4544165b52cef382582ee12d7e7798f101262ce221adc2c"
GITHUB = re.compile(r"(?:github:|(?:git\+)?(?:https?|git|ssh)://(?:git@)?github\.com/|git@github\.com:)"
                    r"([\w.-]+/[\w.-]+)/?")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def pinned(path, expected):
    raw = path.read_bytes()
    if sha(raw) != expected:
        raise ValueError(f"Changed inventory: {path}")
    return json.loads(raw)


def package_key(row):
    return row["package"], row["version"]


def package_pins(folder, inventory, manifests, repositories):
    entries = {}
    for name, expected in manifests.items():
        for index, row in enumerate(pinned(folder / name, expected)):
            if not row.get("version") or row.get("failure"):
                continue
            key = package_key(row)
            if key in entries:
                raise ValueError(f"Ambiguous package: {key}")
            entries[key] = name, index, row

    packages, counts = {}, Counter()
    for report in inventory["packages"]:
        count = report["counts"].get("unique", 0)
        if not count:
            continue
        key = package_key(report)
        name, index, item = entries[key]
        if not report["integrityVerified"] or not item["integrity"] or key in packages:
            raise ValueError(f"Missing archive integrity record or repeated package: {key}")
        if "batch" in report and (name != f"manifest-{report['batch']}.json" or index != report["number"]):
            raise ValueError(f"Archive index mismatch: {key}")

        repo = item["repo"]
        url = repo["url"] if isinstance(repo, dict) else repo
        match = GITHUB.fullmatch(url.strip().lower().split("#")[0])
        project = report["project"]
        if not match or match.group(1).removesuffix(".git") != project:
            raise ValueError(f"Repository mismatch: {key}")
        identity = repositories.get(project, {})
        canonical = identity.get("canonical", project)
        packages[key] = dict(project=canonical, originalProject=project, package=key[0], version=key[1],
                             license=item.get("license") or "unknown", repository=repo,
                             repositoryId=identity.get("id"), ownerId=identity.get("ownerId"),
                             url=item["url"], integrity=item["integrity"], manifest=name, manifestIndex=index)
        counts[key] = count
    return packages, counts


def collection_source(group, inventory):
    if group == "transfer":
        return TRANSFER / "sources.jsonl"

    # Pinned acquisition reports can refer to a directory on the original host.
    directory = os.environ.get("STUDY_ACQUISITION_DIR")
    if not directory:
        return Path(inventory["output"])

    root = Path(directory)
    if group != "external-selection":
        root = root / f"npm-{group}"
    return root / "sources.jsonl"


def records(corpus, repositories, summary):
    transfer = corpus == "transfer"
    folder = TRANSFER if transfer else PAPER / "yices-20261212" / corpus
    acquisition = folder / ("acquisition-2.json" if transfer else "acquisition.json")
    inventory = pinned(acquisition, ACQUISITIONS[corpus])
    manifests = TRANSFER_PINS if transfer else {"packages.json": inventory["manifestSha256"]}
    packages, expected = package_pins(folder, inventory, manifests, repositories)
    source = collection_source(corpus, inventory)

    checksum = hashlib.sha256()
    counts = Counter()
    with source.open("rb") as stream:
        for number, raw in enumerate(stream, start=1):
            checksum.update(raw)
            row = json.loads(raw)
            key = package_key(row)
            package = packages[key]
            valid = row["project"] == package["originalProject"] and sha(row["text"].encode()) == row["sha256"]
            if not valid:
                raise ValueError(f"Invalid source: {source}:{number}")
            counts[key] += 1
            yield dict(**package, corpus=corpus, sourceLine=number, file=row["file"],
                       sha256=row["sha256"], text=row["text"])

    if checksum.hexdigest() != inventory["sha256"] or counts != expected:
        raise ValueError(f"Source checksum or per-package counts differ: {source}")
    summary[corpus] = dict(source=str(source), sha256=inventory["sha256"], rows=sum(counts.values()),
                           acquisition=str(acquisition.relative_to(PAPER)), acquisitionSha256=ACQUISITIONS[corpus],
                           manifests=manifests, packages=len(packages), projects=len({p["project"] for p in packages.values()}))


def export(output):
    manifest = output.with_suffix(".manifest.json")
    if output.exists() or manifest.exists():
        raise FileExistsError("Use a fresh output and manifest path")
    repositories = pinned(TRANSFER / "repositories.json", REPOSITORIES)
    sources, corpora = [], {}
    checksum = hashlib.sha256()
    with TemporaryDirectory(dir=output.parent) as tmp:
        data = Path(tmp) / "sources.jsonl"
        metadata = Path(tmp) / "manifest.json"
        with data.open("wb") as stream:
            for corpus in ACQUISITIONS:
                for row in records(corpus, repositories, corpora):
                    line = (json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n").encode()
                    checksum.update(line)
                    stream.write(line)
                    del row["text"]
                    sources.append(row)

        summary = dict(rows=len(sources), uniqueTexts=len({s["sha256"] for s in sources}),
                       projects=len({s["project"] for s in sources}),
                       packages=len({package_key(s) for s in sources}),
                       unknownLicenseRows=sum(s["license"] == "unknown" for s in sources),
                       sha256=checksum.hexdigest(), bytes=data.stat().st_size)
        report = dict(summary=summary, repositoriesSha256=REPOSITORIES, corpora=corpora, sources=sources)
        with metadata.open("w", encoding="utf-8") as stream:
            json.dump(report, stream, ensure_ascii=False, separators=(",", ":"))
            stream.write("\n")
        os.link(data, output)
        os.link(metadata, manifest)
    print(json.dumps(summary))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", metavar="OUT", type=Path)
    export(parser.parse_args().output)
