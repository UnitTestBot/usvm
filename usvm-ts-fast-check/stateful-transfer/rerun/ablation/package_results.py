"""Archive only the experiment inputs, outputs, observer, configurations and analysis code."""
import argparse
import hashlib
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED

from replay import read, sha


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def entries(base, plain, batch):
    code = Path(__file__).resolve().parents[1]
    files = {}
    for name in ("plan.json", "ten.json", "eight.json", "run.log", "check.log", "replay.log",
                 "native.log", "audit.log", "results.json", "cases.json", "pairs.csv", "coverage.html",
                 "results.ru.md", "paper.en.md", "paper-check.log"):
        files[name] = base / name

    plan = read(base / "plan.json")
    for job in plan["jobs"]:
        folder = base / job["label"]
        for name in ("process.json", "request.json", "stderr", "campaign.json"):
            path = folder / name
            if name == "campaign.json" and not path.exists():
                assert not read(folder / "process.json").get("campaignSha256")
                continue
            files[str(path.relative_to(base))] = path
    for name in ("controls", "receipts", "subjects", "observer"):
        for path in (base / name).rglob("*"):
            if path.is_file() and "__pycache__" not in path.parts:
                files[str(path.relative_to(base))] = path

    for path in (code / "ablation").iterdir():
        if path.suffix in (".py", ".html", ".cjs"):
            files["code/ablation/" + path.name] = path
    for name in ("configure.sh", "coverage/campaign.py", "coverage/install_batch.py", "plain/fast.cjs",
                 "plain/direct_ten.py", "plain/fast.py", "plain/ten.py", "plain/eight.py", "hint/UsvmEdgeGuidance.patch"):
        files["code/" + name] = code / name
    for package in ("real", "clients"):
        for path in (code / package).glob("*.py"):
            files["code/" + str(path.relative_to(code))] = path
    for name in ("coverage.patch", "hint-first/runtime.json", "hint-first/build.json", "hint-first/coverage-batch.json"):
        files["engine/" + name] = batch / name
    for panel in ("ten", "eight"):
        for name in ("jobs.jsonl", "pins.json"):
            files[f"engine/{panel}/{name}"] = plain / panel / name
    files["engine/matched-clients/pins.json"] = plain.parent / "matched-clients/pins.json"

    build = read(batch / "hint-first/build.json")
    assert build["updated"]["usvm-ts-pbt.jar"] == plan["hintSha256"]
    for name, checksum in build["sources"].items():
        path = plain.parent / "build/usvm-ts-pbt/src/main/kotlin/org/usvm/ts/pbt/usvm" / name
        assert sha(path) == checksum
        files["engine/" + name] = path
    for name, checksum in plan["adapter"].items():
        path = batch / "hint-first/runtime/arithmetic/dist/src" / name
        assert sha(path) == checksum
        files["engine/adapter/" + name] = path
    controls = read(base / "controls/manifest.json")
    for panel, script in (("ten", "replay.cjs"), ("eight", "guarded.cjs")):
        head, sep, _ = (base / "observer" / script).read_bytes().partition(b"function fresh() {")
        assert sep
        driver = head + b"\n" + (code / "plain/fast.cjs").read_bytes()
        assert digest(driver) == controls["sources"][panel]["driver"]
        yield f"code/direct-{panel}.cjs", driver

    for name, path in sorted(files.items()):
        assert not Path(name).is_absolute() and ".." not in Path(name).parts
        yield name, path.read_bytes()


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    for arg in ("base", "plain", "batch"):
        ap.add_argument(arg, type=Path)
    args = ap.parse_args()
    if not __debug__:
        raise ValueError("Run without -O")
    archive = args.base / "usvm-806-ablation.zip"
    manifest = {}
    with ZipFile(archive, "x", compression=ZIP_DEFLATED, compresslevel=6) as z:
        for name, raw in entries(args.base, args.plain, args.batch):
            assert name not in manifest
            manifest[name] = digest(raw)
            z.writestr(name, raw)
        checksums = "".join(f"{value}  {name}\n" for name, value in manifest.items())
        z.writestr("SHA256SUMS", checksums)

    with ZipFile(archive) as z:
        assert len(z.namelist()) == len(manifest) + 1
        for name, expected in manifest.items():
            assert digest(z.read(name)) == expected
    checksum = sha(archive)
    archive.with_suffix(".zip.sha256").write_text(f"{checksum}  {archive.name}\n")
    print(archive, len(manifest), checksum)


if __name__ == "__main__":
    main()
