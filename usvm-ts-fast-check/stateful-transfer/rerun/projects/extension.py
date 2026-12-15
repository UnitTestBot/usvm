"""Scan pinned ICCQ source files outside the five npm collections and both prior panels."""
import argparse
import base64
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import subprocess

from corpus import DATA_ROOT, PAPER


HERE = Path(__file__).resolve().parent
ADAPTER = HERE.parents[3] / "usvm-ts-fast-check/fast-check-adapter"
ICCQ = DATA_ROOT / "iccq2026-paper/experiments"
FROZEN = ICCQ / "class-coverage-round-robin-20261002/startup-200-20261015"
PROJECTS = ICCQ / "coverage-closest-uncovered-20261001/source-main-manifest-yices-v1.json"
CLASSES = PAPER / "evidence/ts-source-manifest.json"
PINS = {
    "projects": "c2138c9999e86aeb0f2e27675326e5e69cbe5e4303cc99157caf398e8a0667c2",
    "classes": "b7580aafe1729c9840b4b02fa4124a70aa09f8a925febc2cdbbc1c60814e1dfd",
    "families": "1128c90953c190ea78810ff4a67419a0e5b09c8ea783ba3b876bb4019a5962fb",
    "collections": "d79fddb0cdfb66c641208c94266e3a35b125835f10114a60335ab2e711968fe4",
    "scanner": "570abcb4a0b3e7e4327cb2daca92e2801ce8de479f9791fb964f9d9962dc6ab2",
    "typescriptPackage": "5a0bb7f286c4b3f1413a42c05f902311b161f70e5f52d9da10490443bfd595a3",
    "typescript": "e5f1f6b3e82228a89873cc7b941b2465185e839c0692860f83e3e63e53f94c2b",
}
GITHUB = re.compile(r"(?:github:|(?:git\+)?(?:https?|ssh|git)://(?:git@)?(?:www\.)?github\.com/|git@github\.com:)"
                    r"([\w.-]+/[\w.-]+)(?:/tree/.*|/)?")
EXCLUDED = re.compile(r"/(__tests__|tests?|spec|fixtures?|examples?|benchmarks?|node_modules|build|dist)/"
                      r"|\.(test|spec|d)\.ts$", re.I)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def checked(path, pin):
    data = path.read_bytes()
    if sha(data) != pin:
        raise ValueError(f"Changed input: {path}")
    return data


def exclusions(families, collections):
    panels = json.loads(checked(families, PINS["families"]))
    npm = json.loads(checked(collections, PINS["collections"]))
    prior = {row["project"] for key in ("rows", "earlier") for row in panels[key]}
    prior.update(row[k] for row in npm["sources"] for k in ("project", "originalProject"))
    return {name.lower().removesuffix(".git") for name in prior}


def package_for(root, name, project, pins):
    for parent in Path(name).parents:
        key = (parent / "package.json").as_posix()
        if key not in pins:
            continue
        package = json.loads(checked(root / key, pins[key]))
        if not package.get("license") or not package.get("repository"):
            continue
        repo = package["repository"]
        url = repo.get("url") if isinstance(repo, dict) else repo
        match = GITHUB.fullmatch(url.lower())
        if not match or match.group(1).removesuffix(".git") != project:
            return None
        return dict(repository=repo, license=package["license"], packageFile=key,
                    packageSha256=pins[key], packageName=package.get("name"))
    return None


def sources(prior, dropped):
    projects = json.loads(checked(PROJECTS, PINS["projects"]))["projects"]
    revisions = {p["projectId"]: p["revision"] for p in projects}
    classes = json.loads(checked(CLASSES, PINS["classes"]))["classes"]
    seen = {}
    for index, entry in enumerate(classes):
        original = Path(entry["sourceRoot"])
        graph, folder, project_id = original.parts[-3:]
        project = project_id.replace("--", "/", 1).lower()
        revision = revisions[project_id]
        identity = f'{project_id}@{revision}:{entry["sourceFile"]}#{entry["className"]}'
        if entry["identity"] != identity or entry["projectRevision"] != revision:
            raise ValueError(f"Inconsistent project revision at class {index}")
        if graph not in ("production-startup-graph-200-v3", "production-startup-graph-200-v5") or folder != "sources":
            raise ValueError(f"Unexpected frozen root: {original}")
        if project in prior or not entry["acquisitionComplete"]:
            dropped["priorClasses" if project in prior else "incompleteClasses"] += 1
            continue

        root = FROZEN / graph / folder / project_id
        pins = entry["inputSha256"]
        for name, pin in sorted(pins.items()):
            if not name.endswith(".ts") or EXCLUDED.search("/" + name):
                continue
            key = (project, name)
            if key in seen:
                if seen[key] != pin:
                    raise ValueError(f"Conflicting file hashes: {key}")
                continue
            metadata = package_for(root, name, project, pins)
            if not metadata:
                dropped["missingPackageBindingOccurrences"] += 1
                continue

            data = checked(root / name, pin)
            seen[key] = pin
            integrity = "sha256-" + base64.b64encode(bytes.fromhex(pin)).decode()
            yield dict(**metadata, project=project, originalProject=project, package=project, version=revision,
                       projectId=project_id, projectRevision=revision, repositoryId=None, ownerId=None,
                       url=f"https://github.com/{project}/blob/{revision}/{name}",
                       integrity=integrity, integrityScope="source-file", corpus="iccq",
                       manifest=str(CLASSES.relative_to(DATA_ROOT)), manifestIndex=index, identity=identity,
                       acquisitionSha256=entry["acquisitionSha256"], sourceRoot=str(root.relative_to(DATA_ROOT)),
                       file=name, sha256=pin, text=data.decode())


def export(families, collections, output, supplement=None):
    prior = exclusions(families, collections)
    scanner = HERE / "scan.cjs"
    checked(scanner, PINS["scanner"])
    checked(ADAPTER / "node_modules/typescript/package.json", PINS["typescriptPackage"])
    checked(ADAPTER / "node_modules/typescript/lib/typescript.js", PINS["typescript"])

    dropped = Counter()
    rows = list(sources(prior, dropped))
    output.mkdir(parents=True, exist_ok=True)
    source, candidates = output / "sources.jsonl", output / "candidates.jsonl"
    with source.open("x", encoding="utf-8") as stream:
        for line, row in enumerate(rows, start=1):
            row["sourceLine"] = line
            stream.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")

    command = ["node", scanner, source, ADAPTER, candidates]
    pins = dict(PINS)
    if supplement is not None:
        pins["supplement"] = "e328dab060945034439f907218a5b599817f50328b3fb6fefe7ed072affd675b"
        prior.update(json.loads(checked(supplement, pins["supplement"])))
        command.append(supplement)
    with (output / "scan.log").open("x") as log:
        subprocess.run(command, check=True, stdout=log)

    selected = [json.loads(line) for line in candidates.read_bytes().splitlines()]
    for item in selected:
        row = rows[item["sourceLine"] - 1]
        content = row["text"].encode("utf-16-le")
        body = content[2 * item["start"]:2 * item["end"]].decode("utf-16-le")
        if item["body"] != body or sha(body.encode()) != item["bodyHash"] or item["project"] in prior:
            raise ValueError(f'Invalid extraction in {item["project"]}')

    report = dict(pins=pins, projectsManifest=str(PROJECTS.relative_to(DATA_ROOT)), dropped=dropped,
                  rows=len(rows), projects=len({row["project"] for row in rows}), sourcesSha256=sha(source.read_bytes()),
                  candidates=len(selected), candidateProjects=sorted({item["project"] for item in selected}),
                  candidatesSha256=sha(candidates.read_bytes()))
    with (output / "sources.manifest.json").open("x") as stream:
        json.dump(report, stream, indent=2)
        stream.write("\n")
    print(json.dumps(report))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("families", type=Path)
    parser.add_argument("collections", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--supplement", type=Path, help="Use the extended scanner with the pinned exclusion list")
    args = parser.parse_args()
    export(args.families, args.collections, args.output, supplement=args.supplement)
