"""Repeat the 18 s #806 pilot, counter and frontend checks separately from the study.

Source rerun/configure.sh first. Run python3 -B rerun/legacy/pilot.py NEW_DIR --reference "$V".
The pilot and counter use the old frontend, four #785 jars with rebuilt PBT, and SYMBOLIC_ONLY.
Only the seven frontend checks use both frontend versions.
"""
import argparse
from collections import Counter
import json
import os
from pathlib import Path
import shutil
from zipfile import ZipFile

from reports import tests
from run import command, configure, now, plans_match
from sources import ARCHIVES, check, digest, read, require, save, verify_runtime

PILOT = "0e654c0ee07002a9519418b4bd8408c73a8dffc265087c7ec4fd55883256d0a0"
STUDY = ARCHIVES["continuation"][1]
PLAN = "pilot-04/protocol.json"


def extract(source, manifest_sha, out, prefixes, plan_name):
    with ZipFile(source) as archive:
        manifest = archive.read("SHA256SUMS")
        require(digest(manifest) == manifest_sha, f"Unexpected manifest in {source}")
        pins = {line[66:]: line[:64] for line in manifest.decode().splitlines()}

        def verified(name):
            raw = archive.read(name)
            require(digest(raw) == pins[name], f"Unexpected content in {name}")
            return raw

        files = {name: sha for name, sha in pins.items() if name.startswith(prefixes)}
        for name in files:
            path = out / name
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open("xb") as f:
                f.write(verified(name))
        return files, json.loads(verified(plan_name))


def prepare(reference, out):
    out.mkdir(parents=True, exist_ok=False)
    files, plan = extract(reference / "usvm-806-evidence.zip", PILOT, out,
                          ("stateful-transfer/", "fast-check-adapter/", "positive.cjs", "verify.cjs"), PLAN)
    extras, later = extract(reference / "continuation/usvm-806-study.zip", STUDY, out,
                            ("fast-check-adapter/node_modules/", "frontend-checks/check.cjs", "frontend-checks/cases/"),
                            "study/806001/protocol.json")
    files.update(extras)
    runtime = plan["runtime"]
    for key in ("node", "typescript", "fastCheck", "java", "adapter", "libraries"):
        require(runtime[key] == later["runtime"][key], f"Dependency changed: {key}")
    lock = "../fast-check-adapter/package-lock.json"
    require(plan["code"][lock] == later["code"][lock], "Different dependency locks")

    # The installed bundle has a fifth JacoDB jar for the later series. Exclude it here.
    source = Path(os.environ["USVM_ENGINE"]).resolve(strict=True)
    build = read(source.parent / "build.json")
    previous = runtime["engine"]
    require(build["base"] == previous and build["default"] == "HINT", "Wrong #785 base or build")
    require(set(build["updated"]) == set(previous), "Wrong engine jar list")
    engine = out / "engine"
    engine.mkdir()
    for name in previous:
        shutil.copyfile(source / name, engine / name)
    runtime["engine"] = build["updated"]

    paths = {k: str(Path(os.environ[k]).resolve(strict=True)) for k in ("USVM_RUNTIME", "JAVA_HOME")}
    paths["USVM_ENGINE"] = str(engine)
    paths["ETS_FRONTEND_DIR"] = str(reference / "selectors/engine/frontend")
    save(out / "expected.json", plan)
    files["expected.json"] = digest((out / "expected.json").read_bytes())
    save(out / "rerun.json", dict(section="pilot", mode="SYMBOLIC_ONLY", feedback=False, node=runtime["node"],
                                 manifests=[PILOT, STUDY], referenceEngine=previous, paths=paths, sources=files,
                                 revised=str(Path(os.environ["ETS_FRONTEND_DIR"]).resolve(strict=True)),
                                 revisedHashes=later["runtime"]["frontend"], declarations=later["runtime"]["declarations"]))


def verify_setup(out):
    receipt = read(out / "rerun.json")
    require(receipt["manifests"] == [PILOT, STUDY], "Wrong pilot archives")
    for name, expected in receipt["sources"].items():
        check(out / name, expected)
    paths = {key: Path(value) for key, value in receipt["paths"].items()}
    require(paths["USVM_ENGINE"] == out / "engine", "Use the original pilot directory")
    plan = read(out / "expected.json")
    runtime = dict(plan["runtime"], declarations=receipt["declarations"])
    verify_runtime(paths, runtime)
    revised = Path(receipt["revised"]) / "dist"
    for name, expected in {**receipt["revisedHashes"], **receipt["declarations"]}.items():
        check(revised / name, expected)
    return receipt, plan


def collect(out, receipt, plan):
    os.environ.update(receipt["paths"])
    save(out / "started.json", dict(started=now(), engine=plan["runtime"]["engine"]))
    base = out / "stateful-transfer"
    command("node", base / "pilot.cjs", out / "pilot-04")
    plans_match(out, {PLAN: plan})
    old = Path(receipt["paths"]["ETS_FRONTEND_DIR"]) / "dist/index.js"
    new = Path(receipt["revised"]) / "dist/index.js"
    command("node", out / "frontend-checks/check.cjs", old, new)
    command("node", out / "positive.cjs", base, out / "positive")
    verify_setup(out)
    save(out / "collected.json", dict(finished=now(), artifacts=artifacts(out)))


def artifacts(out):
    folders = ("pilot-04", "positive", "frontend-checks")
    return {str(path.relative_to(out)): digest(path.read_bytes())
            for folder in folders for path in (out / folder).rglob("*.json")}


def audit(out, receipt, plan):
    require(artifacts(out) == read(out / "collected.json")["artifacts"], "Pilot data changed")
    plans_match(out, {PLAN: plan})
    checks = out / "frontend-checks"
    report = read(checks / "report.json")
    require(report["original"] == plan["runtime"]["frontend"]["index.js"], "Old frontend changed")
    require(report["revised"] == receipt["revisedHashes"]["index.js"], "Revised frontend changed")
    command("node", checks / "check.cjs", output=out / "frontend-verified.json")
    require(read(out / "frontend-verified.json") == report, "Frontend check mismatch")

    os.environ["INTERVAL_HISTORY"] = "1"
    tests(out, "pilot", command)
    command("node", out / "verify.cjs", out / "pilot-04", out / "stateful-transfer", output=out / "verified.json")
    command("node", Path(__file__).with_name("pilot-check.cjs"), out, output=out / "replayed.json")
    replay = read(out / "replayed.json")
    original = read(out / "verified.json")
    require(original["calls"] == 6 and original["records"] == replay["pilot"]["records"], "Incomplete pilot")
    rows = read(out / "pilot-04/results.json")
    require(len(rows) == 15, "Incomplete pilot results")
    summary = dict(section="pilot", seed=plan["seed"], budgetMillis=plan["budgetMillis"], mode="SYMBOLIC_ONLY",
                   statuses=Counter(row["status"] for row in rows), archivedVerifier=original,
                   frontendCases=len(list((checks / "cases").glob("*.ts"))), **replay)
    (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out", type=Path)
    parser.add_argument("--reference", type=Path)
    parser.add_argument("--stage", choices=("prepare", "collect", "audit", "all"), default="all")
    args = parser.parse_args()
    destination = args.out.resolve()
    if args.stage in ("prepare", "all") or (args.stage == "collect" and not destination.exists()):
        if not args.reference:
            parser.error("Supply --reference for a new pilot")
        prepare(args.reference.resolve(), destination)
    setup, expected = verify_setup(destination)
    if args.stage == "prepare":
        print("Prepared pilot in", destination)
    else:
        configure(setup, destination)
        if args.stage in ("all", "collect"):
            collect(destination, setup, expected)
        if args.stage in ("all", "audit"):
            audit(destination, setup, expected)
