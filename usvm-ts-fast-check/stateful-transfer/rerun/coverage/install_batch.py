"""Build a separate HINT runtime from checked baseline and batched fast-check adapters."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil


ADAPTER = Path("runtime/arithmetic/dist/src")
EXECUTE = "execute-property.js"
COVERAGE_FILES = {EXECUTE, "execution-coverage.js", "execution-coverage-worker.js"}
HINT_EXECUTE_SHA = "1fe93d2a0a306979095026e4826b7030baabe79736c25f286045d79eefef7b43"
DEFAULT_GENERATOR = b"const baseArbitrary = buildPropertyArbitrary(request.manifest, request.inputSampling, literals);"
STUDY_GENERATOR = b"""const original = buildPropertyArbitrary(request.manifest, request.inputSampling, literals);
    const baseArbitrary = sampleSources
      ? arithmeticControl(original,request.manifest.inputs.map(i=>i.domain),literals,request.seed)
      : original;"""


def sha(data):
    return hashlib.sha256(data).hexdigest()


def hashes(files):
    return {name: sha(data) for name, data in files.items()}


def compiled(folder):
    files = {}
    for path in sorted(folder.iterdir()):
        if not path.is_file() or path.resolve() != path:
            raise ValueError(f"Expected regular compiled adapter file: {path}")
        files[path.name] = path.read_bytes()
    return files


def check_runtime(root, manifest):
    for folder, group in (("engine", "engine"), ("runtime/lib", "libraries"),
                          ("frontend/dist", "frontend"), ("frontend/dist", "declarations")):
        for name, expected in manifest[group].items():
            path = root / folder / name
            if sha(path.read_bytes()) != expected:
                raise ValueError(f"Runtime checksum mismatch: {path}")

    adapter = compiled(root / ADAPTER)
    if hashes(adapter) != manifest["adapter"]:
        raise ValueError(f"Adapter file set or checksum mismatch: {root / ADAPTER}")
    return adapter


def with_arithmetic(plain, frozen):
    # The study added the import, generator selection and helper to emitted JS.
    # Pin the entire donor before borrowing its two verbatim code fragments.
    if sha(frozen) != HINT_EXECUTE_SHA:
        raise ValueError("Expected the pinned HINT #806 arithmetic generator")
    if plain.count(DEFAULT_GENERATOR) != 1 or b"arithmeticControl" in plain:
        raise ValueError("Expected one unmodified fast-check generator selection")

    header = frozen[:frozen.index(b"import { randomInt }")]
    helper = frozen[frozen.index(b"\nfunction arithmeticControl("):]
    return header + plain.replace(DEFAULT_GENERATOR, STUDY_GENERATOR) + helper


def prepare(frozen, baseline, candidate):
    restored = dict(baseline)
    restored[EXECUTE] = with_arithmetic(baseline[EXECUTE], frozen[EXECUTE])
    if restored != frozen:
        raise ValueError("Baseline differs from HINT beyond the arithmetic generator")
    if candidate.keys() != baseline.keys():
        raise ValueError("Candidate and baseline must have identical adapter file names")

    changed = {name for name in candidate if candidate[name] != baseline[name]}
    if not changed or not changed <= COVERAGE_FILES:
        raise ValueError(f"Expected changes only in coverage code, found {sorted(changed)}")
    updated = dict(candidate)
    updated[EXECUTE] = with_arithmetic(candidate[EXECUTE], frozen[EXECUTE])
    return updated, sorted(changed)


def save(path, data):
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def install(original, baseline, candidate, dest):
    if dest.exists() or dest.is_symlink():
        raise FileExistsError(dest)
    original = original.resolve()
    baseline = baseline.resolve()
    candidate = candidate.resolve()
    dest = dest.resolve()
    if {original, baseline, candidate}.intersection(dest.parents):
        raise ValueError("Destination must be outside the input directories")

    source_manifest = (original / "runtime.json").read_bytes()
    manifest = json.loads(source_manifest)
    build = (original / "build.json").read_bytes()
    if json.loads(build)["default"] != "HINT":
        raise ValueError("Expected a HINT runtime")

    frozen = check_runtime(original, manifest)
    before = compiled(baseline / "dist/src")
    after = compiled(candidate / "dist/src")
    updated, changed = prepare(frozen, before, after)

    dest.mkdir(parents=True, exist_ok=False)
    for folder in ("engine", "runtime", "frontend"):
        shutil.copytree(original / folder, dest / folder, symlinks=True)
    for name in changed:
        (dest / ADAPTER / name).write_bytes(updated[name])

    installed = dict(manifest, adapter=hashes(updated))
    check_runtime(dest, installed)
    save(dest / "runtime.json", installed)
    save(dest / "coverage-batch.json", {
        "changed": changed,
        "originalRuntimeSha256": sha(source_manifest),
        "installedRuntimeSha256": sha((dest / "runtime.json").read_bytes()),
        "buildSha256": sha(build),
        "original": manifest["adapter"],
        "baseline": hashes(before),
        "candidate": hashes(after),
        "installed": installed["adapter"],
    })
    # configure.sh requires this marker. Write it only after verifying the copy.
    (dest / "build.json").write_bytes(build)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("original", type=Path)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("dest", type=Path)
    args = parser.parse_args()

    install(args.original, args.baseline, args.candidate, args.dest)
    print(args.dest.resolve())


if __name__ == "__main__":
    main()
