"""Collect #806 with an engine built with HINT as its default feedback policy."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile


HERE = Path(__file__).resolve().parent
CODE = HERE.parents[1] / "directions"
JAZZER = "jazzer.js-fuzzer-4.0.0.tgz"
JACODB = "jacodb-ets-806.jar"


def digest(file):
    return hashlib.sha256(file.read_bytes()).hexdigest()


def read(file):
    return json.loads(file.read_bytes())


def save(file, value):
    with file.open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2)
        stream.write("\n")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check(path, expected):
    require(digest(path) == expected, f"Different SHA-256 for {path}")


def command(*args, output=None):
    print("+", *args, file=sys.stderr, flush=True)
    if output is None:
        subprocess.run(args, check=True)
    else:
        with output.open("wb") as stream:
            subprocess.run(args, stdout=stream, check=True)


def configure_node(version):
    node = shutil.which("node")
    require(node, "Node.js is missing from PATH")
    actual = subprocess.check_output([node, "--version"], text=True).strip()
    require(actual == version, f"Expected Node.js {version}, got {actual}")
    os.environ["PATH"] = str(Path(node).resolve().parent) + os.pathsep + os.environ["PATH"]
    for key in ("ARKANALYZER_DIR", "INTERVALTREE_DEBUG"):
        os.environ.pop(key, None)


def collect_native(out, reference):
    require(reference is not None, "Supply --reference with the original directions archive directory")
    require(not out.exists(), f"Choose a new output directory, {out} exists")
    original = read(reference / "native/plan.json")
    runtime = read(reference / "runtime.json")
    require(runtime == original["runtime"], "Reference runtime differs from its native plan")
    configure_node(original["node"])
    command("ps", "-Ao", "pcpu=,comm=", output=Path(os.devnull))
    for key in ("USVM_ENGINE", "USVM_RUNTIME", "ETS_FRONTEND_DIR", "JAVA_HOME"):
        require(os.environ.get(key), f"Set {key} before collecting")
        os.environ[key] = str(Path(os.environ[key]).resolve(strict=True))

    engine = Path(os.environ["USVM_ENGINE"])
    jars = {name: engine / name for name in runtime["engine"]}
    if not jars[JACODB].is_file():
        roots = [reference / "engine", reference.parent / "continuation/engine",
                 Path(os.environ["USVM_RUNTIME"]).parent / "engine"]
        jars[JACODB] = next((p / JACODB for p in roots if (p / JACODB).is_file()), jars[JACODB])
    check(jars[JACODB], runtime["engine"][JACODB])
    pins = {name: digest(file) for name, file in jars.items()}
    require(pins["usvm-ts-pbt.jar"] != runtime["engine"]["usvm-ts-pbt.jar"],
            "The original MIX engine was supplied. Set USVM_ENGINE to the HINT build")
    check(Path(os.environ["JAVA_HOME"]) / "bin/java", runtime["java"])
    for file, expected in original["code"].items():
        check(CODE / file, expected)

    concrete = read(reference / "concrete/plan.json")
    check(reference / JAZZER, concrete["jazzer"])
    out.mkdir(parents=True)
    (out / "engine").mkdir()
    for name, source in jars.items():
        shutil.copyfile(source, out / "engine" / name)

    shutil.copyfile(reference / JAZZER, out / JAZZER)
    with tarfile.open(out / JAZZER, "r:gz") as archive:
        for entry in archive.getmembers():
            path = Path(entry.name)
            valid = path.parts and path.parts[0] == "package" and ".." not in path.parts
            require(valid and (entry.isfile() or entry.isdir()), f"Invalid archive entry {entry.name}")
            archive.extract(entry, out)

    runtime["engine"] = pins
    save(out / "runtime.json", runtime)
    save(out / "rerun.json", dict(guidedDefault="HINT", referenceEngine=original["runtime"]["engine"],
                                runtime=digest(out / "runtime.json"), node=original["node"],
                                fc=concrete["fc"], ts=concrete["ts"], jazzer=concrete["jazzer"]))
    os.environ["USVM_ENGINE"] = str(out / "engine")
    command("node", CODE / "collect.cjs", out / "native")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=["native", "concrete", "partial", "analyze", "verify", "all"])
    parser.add_argument("out", type=Path)
    parser.add_argument("--reference", type=Path, help="Original unpacked #806 directions directory")
    args = parser.parse_args()
    out = args.out.resolve()
    if args.stage in ("native", "all"):
        collect_native(out, args.reference)
    if args.stage != "native":
        from stages import run_stages
        run_stages(out, args.stage)


if __name__ == "__main__":
    main()
