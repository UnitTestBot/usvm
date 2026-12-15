"""Collect offline license evidence for 95 primary or 22 supplementary bodies, excluding complete modules."""
import argparse
import base64
from collections import Counter
import csv
import hashlib
import io
from itertools import chain
import json
import os
from pathlib import Path
import re
import tarfile
import zlib

import corpus


SELECTION = "00e0b2b29e3fc7fdb962f9a1e3c8a21187da0f5ce737e2dd4f1ae6ab56aaa114"
BODIES = "6ee142e6617456508f4792217a121f73e27bc02a7245a6e7b1f4f5b4dd5bf8a1"
EXTRA_SELECTION = "6ad47bb6c6e43d3e151e8acbd68a656164e82e2ebc56859663fde74afe9aabe3"
EXTRA_BODIES = "bb0f5f6764ba32052e1f13ece6fa9773013c65319ac9add72568274cb3558488"
ICCQ_SOURCES = "adeeec9c750a66a5e63123fe091bf35e0ca7fd7af7d7a79256e9b6a1c2840668"
CACHE = Path(os.environ.get("STUDY_ACQUISITION_DIR", corpus.TRANSFER))
MIB = 1024 ** 2
COMMENTS = re.compile(r"/\*.*?\*/|(?:^[ \t]*//[^\n]*(?:\n|$))+", re.MULTILINE | re.DOTALL)
NOTICE = re.compile(r"copyright|\blicen[cs](?:e|ed|es|ing)\b|\(c\) |SPDX|©|\bcopyleft\b|"
                    r"\b(?:MIT|GPL|BSD|ISC|AGPL|EPL|Apache)\b|Creative Commons", re.I)
DOC = re.compile(r"licen[cs]e|copying|notice|copyright|authors|contributors|patents", re.I)
ROOT = re.compile(r"package/(?:licen[cs]e|copying)(?:\.(?:md|txt))?", re.I)
PERMISSIVE = {"MIT", "Apache-2.0", "ISC", "BSD-2-Clause", "BSD-3-Clause"}
RECIPROCAL = {"AGPL-3.0", "GPL-2.0-or-later", "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0",
              "LGPL-3.0", "MPL-2.0 OR GPL-3.0-or-later"}

# These notes apply to the exact versions pinned above. Do not infer a grant from package metadata.
NOTES = {
    "@amcharts/amcharts5": "Obtain LICENSE. Enclosing hslToRgb credits an adaptation from axonflux.com.",
    "mapbox-gl": "Obtain LICENSE.txt and check its scope for the bundled style-spec file.",
    "@tldraw/editor": "Obtain LICENSE.md and check terms for extracted code.",
    "@esotericsoftware/spine-core": "Spine Runtimes header refers to section 2 of the Spine Editor agreement. "
                                    "The alternative requires a license for each user and preservation of terms and copyright.",
    "igniteui-angular": "MIT applies only to listed items and associated code. IgxScrollInertiaDirective "
                        "is not named. Check applicability of commercial terms and limited educational use.",
    "kaplay": "LICENSE.md adds restrictions on ML training, improvement and inclusion in training datasets "
              "despite MIT metadata. Retain the actual text and review proposed usage.",
    "@visactor/vrender-core": "MIT metadata. The source contains a Baidu BSD-3-Clause notice for zrender. "
                              "Preserve it and check its applicability to quadraticExtremum.",
    "@vivliostyle/core": "AGPL-3.0 is deprecated. The file header states AGPL-3.0-or-later. "
                         "Review source availability on distribution and network use of modified versions.",
    "@hebcal/core": "Review GPL-2.0-or-later obligations for distribution, modifications and corresponding source.",
    "@theia/core": "Review EPL-2.0 source obligations. Secondary GPL terms with Classpath exception are conditional.",
    "@cantoo/pdf-lib": "UPNG has its own Photopea MIT notice in src/packages/upng/LICENSE.",
    "@antv/g": "File credits Gaëtan Renaudeau and gre/bezier-easing under MIT. Verify original notice.",
    "fabric": "rgb2Hsl credits an adaptation from gist.github.com/mjackson/5311256. Check upstream terms.",
    "chart.js": "Easing functions credit Robert Penner's equations. Check upstream terms.",
    "@bsv/sdk": "Check historical and third-party terms, PATENTS, NOTICE and referenced LICENSES files. "
                "The Apache declaration is limited to current first-party contributions.",
    "klinecharts": "Retain NOTICE and check TradingView attribution.",
    "@stellar/stellar-sdk": "The package license includes a separate MIT notice for base58.",
    "@hpcc-js/common": "Root file contains an Apache notice and separate BSD terms for other algorithms.",
    "hls.js": "Root file contains an Apache notice and Brightcove attribution for other files.",
    "@ckeditor/ckeditor5-engine": "Obtain LICENSE.md for this version. The file refers to CKSource licensing options.",
    "web3-utils": "Deprecated LGPL-3.0 declaration. Both file header and package LICENSE state LGPL-3.0-or-later. "
                  "The latter is only a notice. Review modification and source obligations and supply LGPL and GPL terms.",
    "cubing/cubing.js": "Check which alternative applies to the extraction and preserve its notices and source "
                       "obligations under MPL-2.0 or GPL-3.0-or-later.",
    "@ngrx/store": "The source file credits Google and refers to the Angular MIT license. "
                   "Verify that notice in addition to package-level attribution.",
}


def cases_for(base, *, selection=SELECTION, bodies=BODIES, count=95):
    accepted = corpus.pinned(base / "selection.json", selection)["accepted"]
    plan = corpus.pinned(base / "bodies.json", bodies)
    jobs = [job for job in plan["jobs"] if job["term"].startswith("fn-")]
    terms = {row["term"] for row in accepted}
    if len(terms) != count or len(accepted) != count or Counter(j["term"] for j in jobs) != {t: 12 for t in terms}:
        raise ValueError("Wrong set of functions")

    cases = {}
    for row in accepted:
        term = row["term"]
        path = base / "subjects" / term
        hashes = {j["caseSha256"] for j in jobs if j["term"] == term}
        digest, = hashes
        case = corpus.pinned(path / "case.json", digest)
        origin = case["origin"]
        expected = dict(term=case["term"], project=origin["project"].lower(), kind=case["kind"],
                        name=origin["name"], tokenHash=origin["tokenHash"])
        if expected != row:
            raise ValueError(f"Selection mismatch for {term}")
        for name, pin in case["pins"].items():
            if corpus.sha((path / "source" / name).read_bytes()) != pin:
                raise ValueError(f"Input mismatch for {term}/{name}")
        cases[term] = dict(term=term, caseSha256=digest, subjectSha256=case["pins"]["subject.ts"], origin=origin)
    return cases


def originals(cases):
    repositories = corpus.pinned(corpus.TRANSFER / "repositories.json", corpus.REPOSITORIES)
    for group, pin in corpus.ACQUISITIONS.items():
        transfer = group == "transfer"
        folder = corpus.TRANSFER if transfer else corpus.PAPER / "yices-20261212" / group
        inventory = corpus.pinned(folder / ("acquisition-2.json" if transfer else "acquisition.json"), pin)
        manifests = corpus.TRANSFER_PINS if transfer else {"packages.json": inventory["manifestSha256"]}
        packages, _ = corpus.package_pins(folder, inventory, manifests, repositories)
        source = corpus.collection_source(group, inventory)
        wanted = {r["origin"]["sourceLine"]: r for r in cases.values() if r["origin"]["corpus"] == group}

        checksum = hashlib.sha256()
        with source.open("rb") as stream:
            for number, line in enumerate(stream, start=1):
                checksum.update(line)
                if number not in wanted:
                    continue
                case = wanted.pop(number)
                origin = case["origin"]
                row = json.loads(line)
                package = packages[corpus.package_key(row)]
                expected = dict(**package, file=row["file"], sha256=corpus.sha(row["text"].encode()))
                if row["project"] != package["originalProject"] or row["sha256"] != expected["sha256"]:
                    raise ValueError(f"Invalid source {source}:{number}")
                if any(origin[k] != v for k, v in expected.items()):
                    raise ValueError(f"Origin mismatch for {case['term']}")

                case.update(acquisitionSha256=pin, manifestSha256=manifests[origin["manifest"]],
                            sourceCollectionSha256=inventory["sha256"])
                yield case, row["text"], source.parent
        if wanted or checksum.hexdigest() != inventory["sha256"]:
            raise ValueError(f"Source inventory mismatch for {group}")


def iccq_originals(cases, source):
    import extension

    lines = extension.checked(source, ICCQ_SOURCES).splitlines()
    projects = corpus.pinned(extension.PROJECTS, extension.PINS["projects"])["projects"]
    classes = corpus.pinned(extension.CLASSES, extension.PINS["classes"])["classes"]
    revisions = {project["projectId"]: project["revision"] for project in projects}
    screens = corpus.PAPER / "state-sequences-20261123/array-predicates/combined/screens"
    selected = [case for case in cases.values() if case["origin"]["corpus"] == "iccq"]
    if len(selected) != 5:
        raise ValueError("Unexpected ICCQ count")

    for case in selected:
        origin = case["origin"]
        row = json.loads(lines[origin["sourceLine"] - 1])
        text = row.pop("text")
        entry = classes[origin["manifestIndex"]]
        receipt_path = screens / entry["classId"] / entry["acquisitionReceipt"]
        receipt = corpus.pinned(receipt_path, entry["acquisitionSha256"])
        root = corpus.DATA_ROOT / origin["sourceRoot"]
        pins = entry["inputSha256"]
        metadata = extension.package_for(root, origin["file"], origin["project"], pins)
        revision = revisions[origin["projectId"]]
        identity = dict(className=entry["className"], identity=entry["identity"], sourceFile=entry["sourceFile"])
        matches_row = all(origin[key] == value for key, value in row.items())
        matches_package = metadata and all(origin[key] == value for key, value in metadata.items())
        matches_receipt = (receipt["acquisitionComplete"] and entry["acquisitionComplete"] and identity in receipt["classes"]
                           and receipt["snapshot"]["inputSha256"] == pins and receipt["sourceRoot"] == entry["sourceRoot"]
                           and entry["identity"] == origin["identity"]
                           and entry["acquisitionSha256"] == origin["acquisitionSha256"])
        case_revisions = {revision, entry["projectRevision"], receipt["projectRevision"], origin["version"],
                          origin["projectRevision"]}
        expected_sri = "sha256-" + base64.b64encode(hashlib.sha256(text.encode()).digest()).decode()
        matches_file = origin["integrityScope"] == "source-file" and origin["integrity"] == expected_sri
        if not all((matches_row, matches_package, matches_receipt, len(case_revisions) == 1, matches_file)):
            raise ValueError(f"ICCQ provenance mismatch for {case['term']}")

        for name in (origin["file"], origin["packageFile"]):
            if receipt["originalInputSha256"][name] != pins[name]:
                raise ValueError(f"Changed ICCQ input {name}")
        if extension.checked(root / origin["file"], pins[origin["file"]]) != text.encode():
            raise ValueError(f"ICCQ file mismatch for {case['term']}")
        has_license_file = any(DOC.search(Path(name).name) for name in pins)
        if has_license_file:
            raise ValueError(f"Review additional ICCQ license documents in {case['term']}")

        package = corpus.pinned(root / origin["packageFile"], origin["packageSha256"])
        root_package = corpus.pinned(root / "package.json", pins["package.json"])
        case.update(acquisitionSha256=entry["acquisitionSha256"], receipt=str(receipt_path.relative_to(corpus.DATA_ROOT)),
                    manifestSha256=extension.PINS["classes"], projectsSha256=extension.PINS["projects"],
                    sourceCollectionSha256=ICCQ_SOURCES, packageJsonSha256=origin["packageSha256"],
                    packageVersion=package["version"], rootPackageJsonSha256=pins["package.json"],
                    rootPackageLicense=root_package.get("license"))
        yield case, text, None


def check_body(case, text):
    # The TypeScript scanner records UTF-16 code units, even for non-BMP characters.
    origin = case["origin"]
    units = text.encode("utf-16-le")
    body = units[2 * origin["start"]:2 * origin["end"]].decode("utf-16-le")
    signature = ", ".join(f"{p}: {t}" for p, t in zip(origin["params"], origin["types"]))
    subject = f"export function subject({signature}) {body}\n"
    valid = (corpus.sha(text.encode()) == origin["sha256"] and corpus.sha(body.encode()) == origin["bodyHash"]
             and corpus.sha(subject.encode()) == case["subjectSha256"])
    if not valid:
        raise ValueError(f"Body differs for {case['term']}")


def find_archive(origin, folder):
    algorithm, b64 = origin["integrity"].split("-", 1)
    digest = base64.b64decode(b64, validate=True).hex()
    name = f"{origin['manifestIndex']:03}.tgz"
    if origin["corpus"] == "transfer":
        batch = Path(origin["manifest"]).stem.removeprefix("manifest-")
        folder = CACHE / "transfer-archives" / batch
    elif origin["corpus"] == "external-selection":
        folder = folder / "npm-selection"
    locations = [("acquisition", folder / name)]
    roots = [Path.home() / ".npm"]
    configured = os.environ.get("npm_config_cache")
    if configured:
        roots.append(Path(configured))
    for root in roots:
        path = root / "_cacache/content-v2" / algorithm / digest[:2] / digest[2:4] / digest[4:]
        locations.append(("npm-cache", path))

    for source, path in locations:
        if not path.is_file():
            continue
        if path.stat().st_size > 16 * MIB:
            raise ValueError(f"Archive too large {path}")
        data = path.read_bytes()
        if algorithm != "sha512" or hashlib.sha512(data).hexdigest() != digest:
            raise ValueError(f"Archive integrity mismatch {path}")
        return source, data
    return "missing", None


def archive_evidence(data, origin, text):
    inflater = zlib.decompressobj(16 + zlib.MAX_WBITS)
    raw = inflater.decompress(data, 80 * MIB)
    if not inflater.eof or inflater.unused_data:
        raise ValueError("Invalid or oversized gzip stream")

    member, _, embedded = origin["file"].partition("::")
    with tarfile.open(fileobj=io.BytesIO(raw), mode="r:") as archive:
        documents = {}
        for item in archive:
            path = Path(item.name)
            document = DOC.search(path.name) or "licenses" in item.name.lower().split("/")
            if not document and item.name not in {"package/package.json", member}:
                continue
            if item.name in documents or not item.isfile() or item.sparse:
                raise ValueError(f"Ambiguous member {item.name}")
            with archive.extractfile(item) as stream:
                documents[item.name] = stream.read()
    metadata = documents.pop("package/package.json")
    pkg = json.loads(metadata)
    if (pkg["name"], pkg["version"], pkg["license"]) != (origin["package"], origin["version"], origin["license"]):
        raise ValueError(f"Package declaration mismatch {origin['package']}")

    source = documents.pop(member)
    index = None
    if embedded:
        mapping = json.loads(source)
        index, = [i for i, name in enumerate(mapping["sources"])
                  if name == embedded and mapping["sourcesContent"][i] == text]
    elif source != text.encode():
        raise ValueError(f"Source mismatch {member}")
    return dict(archiveSha256=corpus.sha(data), packageJsonSha256=corpus.sha(metadata),
                sourceMemberSha256=corpus.sha(source), sourceMapIndex=index), documents


def collect(base, *, iccq_sources=None):
    extra = iccq_sources is not None
    selection, bodies, count = (EXTRA_SELECTION, EXTRA_BODIES, 22) if extra else (SELECTION, BODIES, 95)
    cases = cases_for(base, selection=selection, bodies=bodies, count=count)
    snapshots = iccq_originals(cases, iccq_sources) if extra else ()
    files = {}
    for case, text, folder in chain(originals(cases), snapshots):
        check_body(case, text)
        origin = case["origin"]
        declared = origin["license"]
        spdx = declared if declared in PERMISSIVE | RECIPROCAL | {"LicenseRef-LICENSE"} else None
        review = [NOTES[origin["package"]]] if origin["package"] in NOTES else []
        source, data = find_archive(origin, folder) if folder else ("iccq-snapshot", None)
        evidence, documents = archive_evidence(data, origin, text) if data else ({}, {})
        root = next((key for key in documents if ROOT.fullmatch(key)), None)
        if source == "iccq-snapshot":
            review.append("No license document pinned in ICCQ inputs. Obtain terms and notices for this revision.")
        elif not data:
            review.append("Local archive missing. Only the pinned acquisition record verifies package integrity.")
        elif not root:
            review.append("No package-root LICENSE or COPYING in verified archive.")
        elif declared == "Apache-2.0" and b"END OF TERMS AND CONDITIONS" not in documents[root]:
            review.append("Supply the full Apache-2.0 terms alongside the package notice.")

        receipts = []
        for i, (name, payload) in enumerate(sorted(documents.items())):
            key = f"{case['term']}/archive-{i:02d}.txt"
            files[key] = payload
            receipts.append(dict(member=name, path=key, sha256=corpus.sha(payload)))

        notices = []
        for match in COMMENTS.finditer(text):
            comment = match.group()
            if not NOTICE.search(comment) and not re.search(r"adapted from", comment, re.I):
                continue
            line = text.count("\n", 0, match.start()) + 1
            key = f"{case['term']}/source-line-{line}.txt"
            files[key] = comment.encode()
            notices.append(dict(line=line, path=key, sha256=corpus.sha(files[key])))
        case.update(declaredSpdx=spdx, sourceSpdxTags=re.findall(r"SPDX-License-Identifier: ([^\r\n]+)", text),
                    archive=source, rootDocument=root, documents=receipts, sourceNotices=notices, review=review, **evidence)

    rows = list(cases.values())
    if any("archive" not in row for row in rows):
        raise ValueError("Missing source evidence")
    summary = dict(functions=len(rows), declarations=Counter(r["origin"]["license"] for r in rows),
                   archives=Counter(r["archive"] for r in rows), packageDocuments=sum(len(r["documents"]) for r in rows),
                   rootDocuments=sum(bool(r["rootDocument"]) for r in rows),
                   functionsWithSourceNotices=sum(bool(r["sourceNotices"]) for r in rows),
                   sourceNotices=sum(len(r["sourceNotices"]) for r in rows))
    report = dict(summary=summary, selectionSha256=selection, bodiesSha256=bodies,
                  scope=f"{count} extracted bodies only. Source comments are heuristic matches. Package documents may cover "
                        "other components. No release clearance or determination of the license for any snippet.",
                  changes="Original body in a standalone exported typed function. Review omitted notices, mark changes "
                          "and preserve applicable copyright, license, attribution and disclaimer text before distribution.",
                  declaration="declaredSpdx records the package declaration only. LicenseRef-LICENSE is a local "
                              "reference. SEE LICENSE IN entries have no SPDX identifier. See review for conflicts.",
                  checks="Pinned acquisition inventory, package metadata, collection, file, UTF-16 body range, "
                         "wrapper, selected case and plan. Available archives additionally match SHA-512 SRI, "
                         "package.json name, version and license, and direct or source-mapped file bytes.",
                  rows=rows)
    if extra:
        summary["iccqSnapshots"] = summary["archives"].pop("iccq-snapshot")
        report["checks"] += (" ICCQ entries use project revisions, source SHA-256, original and snapshot input pins, "
                             "acquisition receipts and the nearest pinned package.json. No npm archive is implied. "
                             "The version column is the Git revision for ICCQ. See packageVersion for package metadata.")
    files["manifest.json"] = (json.dumps(report, ensure_ascii=False, indent=2) + "\n").encode()
    table = io.StringIO()
    writer = csv.writer(table, lineterminator="\n")
    writer.writerow(["term", "package", "version", "declared", "declaredSpdx", "archive", "rootDocument",
                     "sourceNotices", "review", "url", "file", "line"])
    for row in rows:
        o = row["origin"]
        writer.writerow([row["term"], o.get("packageName", o["package"]), o["version"], o["license"], row["declaredSpdx"],
                         row["archive"], row["rootDocument"], len(row["sourceNotices"]), " ".join(row["review"]),
                         o["url"], o["file"], o["line"]])
    files["licenses.csv"] = table.getvalue().encode()
    return files, summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("--iccq-sources", type=Path, help="Use the 22-body supplement with the ICCQ sources.jsonl")
    args = parser.parse_args()
    output = args.base / "licenses"
    files, summary = collect(args.base, iccq_sources=args.iccq_sources)
    for relative, data in files.items():
        path = output / relative
        if not path.exists():
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open("xb") as stream:
                stream.write(data)
        if path.read_bytes() != data:
            raise ValueError(f"Different evidence at {path}")
    print(json.dumps(summary))
