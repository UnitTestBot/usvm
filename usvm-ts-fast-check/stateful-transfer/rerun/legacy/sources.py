"""Extract drivers and fixed inputs only. Archived measurements never enter a fresh run."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
import zipfile


PBT = "usvm-ts-pbt.jar"
JACODB = "jacodb-ets-806.jar"
ADDON = "jazzer.js-fuzzer-4.0.0.tgz"
SEEDS = (806001, 806011, 806021)
PROBES = ("naive", "guarded", "complete", "geometry")
ARCHIVES = {
    "continuation": ("study", "bd085bf0ccf87bef9bee9a0d285db08a0ea669e7ec4a466724155c7694efee91"),
    "properties": ("properties", "c4be0e4e54cf85e1497cf76d03c16b195ee13f51b90ec768470379679ec25fff"),
    "comparison": ("comparison", "dbf49f530655797b468ad8fcc1ab1bd0f91d3706f634d51ef7bd1a266435ae4f"),
}
EXTRA = {
    "continuation": ("verify.cjs", "validation/compare.cjs", "all-observations.cjs", "next-seed.cjs", "tables.py"),
    "properties": ("audit.py", "tables.py"),
    "comparison": (ADDON, "table.py"),
}
PLANS = {
    "continuation": [f"study/{seed}/protocol.json" for seed in SEEDS] + ["next-seed/study/806031/protocol.json"],
    "properties": ["series/plan.json"],
    "comparison": ["study/plan.json"],
}


def require(condition, error):
    if not condition:
        raise ValueError(error)


def read(file):
    return json.loads(file.read_bytes())


def save(file, data):
    with file.open("x", encoding="utf-8") as output:
        json.dump(data, output, indent=2)
        output.write("\n")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def check(path, expected):
    require(digest(path.read_bytes()) == expected, f"SHA-256 mismatch: {path}")


def copy_drivers(section, archive, out):
    sums = archive.read("SHA256SUMS")
    require(digest(sums) == ARCHIVES[section][1], "Unexpected source archive")
    pins = {line[66:]: line[:64] for line in sums.decode().splitlines()}

    def verified(name):
        data = archive.read(name)
        require(digest(data) == pins[name], f"Bad checksum: {name}")
        return data

    selected = [name for name in pins if name.startswith(("stateful-transfer/", "fast-check-adapter/"))]
    selected.extend(EXTRA[section])
    for name in selected:
        path = out / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(verified(name))

    # Only the program/seed plans are read, without trials, outcomes, tables or witnesses.
    plans = {name: json.loads(verified(name)) for name in PLANS[section]}
    if section == "continuation":
        # The archive includes the corrected JSON round trip in report(), used by next-seed too.
        original = pins["recovery/pilot.cjs"]
        for name in PLANS[section][:-1]:
            code = plans[name]["code"]
            require(code["pilot.cjs"] == original, "Unexpected original pilot")
            code["pilot.cjs"] = pins["stateful-transfer/pilot.cjs"]
    if section == "comparison":
        with tarfile.open(out / ADDON, "r:gz") as package:
            for member in package:
                path = Path(member.name)
                valid = path.parts and path.parts[0] == "package" and ".." not in path.parts
                require(valid and member.isfile(), f"Unexpected package entry: {member.name}")
                file = out / path
                file.parent.mkdir(parents=True, exist_ok=True)
                with package.extractfile(member) as stream, file.open("xb") as output:
                    shutil.copyfileobj(stream, output)
        for name, sha in plans["study/plan.json"]["jazzer"].items():
            check(out / "package" / name, sha)
            pins["package/" + name] = sha
            selected.append("package/" + name)
    return plans, {name: pins[name] for name in selected}


def engine_files(reference, out, source, previous):
    allowed = {name for name in previous if name != JACODB}
    actual = {file.name for file in source.glob("*.jar")}
    require(actual in (allowed, set(previous)), "Expected four #785 jars, optionally with jacodb-ets-806.jar")
    (out / "engine").mkdir()
    for name, sha in previous.items():
        jar = source / name
        if name == JACODB and not jar.is_file():
            jar = reference / "continuation" / "engine" / name
        if name == PBT:
            with zipfile.ZipFile(jar) as archive:
                archive.getinfo("org/usvm/ts/pbt/usvm/HintPathSelector.class")
            require(digest(jar.read_bytes()) != sha, "Expected the rebuilt PBT jar")
        else:
            check(jar, sha)
        shutil.copyfile(jar, out / "engine" / name)
    return {name: digest((out / "engine" / name).read_bytes()) for name in previous}


def verify_runtime(paths, runtime):
    check(paths["JAVA_HOME"] / "bin/java", runtime["java"])
    folders = {
        "engine": (paths["USVM_ENGINE"], ".jar"),
        "libraries": (paths["USVM_RUNTIME"] / "lib", ".jar"),
        "adapter": (paths["USVM_RUNTIME"] / "arithmetic/dist/src", ".js"),
        "frontend": (paths["ETS_FRONTEND_DIR"] / "dist", ".js"),
        "declarations": (paths["ETS_FRONTEND_DIR"] / "dist", ".d.ts"),
    }
    for group, (folder, suffix) in folders.items():
        present = {str(file.relative_to(folder)) for file in folder.rglob("*" + suffix)}
        require(present == set(runtime[group]), f"Unexpected {group} files: {present ^ set(runtime[group])}")
        for name, expected in runtime[group].items():
            check(folder / name, expected)


def prepare(section, reference, out):
    label, manifest = ARCHIVES[section]
    source = reference / section / f"usvm-806-{label}.zip"
    required = ("USVM_ENGINE", "USVM_RUNTIME", "ETS_FRONTEND_DIR", "JAVA_HOME")
    paths = {key: Path(os.environ[key]).resolve(strict=True) for key in required}
    out.mkdir(parents=True, exist_ok=False)
    with zipfile.ZipFile(source) as archive:
        plans, files = copy_drivers(section, archive, out)
    first = next(iter(plans.values()))
    runtime = first["runtime"]
    node = first.get("node") or runtime["node"]
    require(all(plan["runtime"] == runtime for plan in plans.values()), "Inconsistent original runtime")
    old_engine = runtime["engine"]
    engine = engine_files(reference, out, paths["USVM_ENGINE"], old_engine)
    paths["USVM_ENGINE"] = out / "engine"
    for plan in plans.values():
        plan["runtime"]["engine"] = engine
    verify_runtime(paths, runtime)

    save(out / "runtime.json", runtime)
    save(out / "expected.json", plans)
    save(out / "rerun.json", dict(section=section, mode="SYMBOLIC_ONLY", feedback=False, node=node,
                                 archive=source.name, manifest=manifest, referenceEngine=old_engine,
                                 paths={key: str(path) for key, path in paths.items()},
                                 expected=digest((out / "expected.json").read_bytes()), sources=files))


def verify_setup(out, section):
    receipt = read(out / "rerun.json")
    require(receipt["section"] == section and receipt["manifest"] == ARCHIVES[section][1], "Wrong section")
    check(out / "expected.json", receipt["expected"])
    for file, expected in receipt["sources"].items():
        check(out / file, expected)
    plans = read(out / "expected.json")
    runtime = read(out / "runtime.json")
    require(list(plans) == PLANS[section], "Wrong plan list")
    require(all(p["runtime"] == runtime for p in plans.values()), "Changed runtime")
    for file, expected in runtime["engine"].items():
        check(out / "engine" / file, expected)
    return receipt, plans
