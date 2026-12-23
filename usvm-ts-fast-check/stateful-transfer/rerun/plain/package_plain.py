"""Local evidence bundle. Include measured JSON, receipts and scripts, with no runtimes or caches."""
import ast
from hashlib import sha256
import json
from pathlib import Path
import re
import sys
from zipfile import ZipFile, ZIP_DEFLATED

from compare import read, digest


def files(out):
    for name in ["results.ru.md", "paper.en.md", "coverage.html", "pairs.csv", "clients.csv",
                 "comparison.json", "discriminant.json", "build.json", "ten_clock/clock.json", "ten_clock/new_gaps.json"]:
        yield name, out / name
    for path in out.glob("*.log"):
        if path.name != "eight-preview.log":
            yield path.name, path

    for panel in ("eight", "ten", "ten_clock"):
        root = out / panel
        for name in ("jobs.jsonl", "pins.json"):
            yield panel + "/" + name, root / name
        for doc in (root / "report").rglob("*"):
            if doc.is_file() and doc.suffix in {".csv", ".json"}:
                yield doc.relative_to(out).as_posix(), doc
        for row in (json.loads(line) for line in (root / "jobs.jsonl").read_bytes().splitlines()):
            folder = root / row["label"]
            proc = read(folder / "process.json")
            required = ["request.json", "process.json"]
            if "campaignSha256" in proc:
                required.append("campaign.json")
            for name in required:
                path = folder / name
                yield path.relative_to(out).as_posix(), path

    for panel in ("fast", "direct_ten"):
        root = out / panel
        for name in ("plan.json", "runs.json"):
            yield panel + "/" + name, root / name
        copied = set()
        for row in read(root / "runs.json"):
            folder = root / row["label"]
            required = ["result.json", "spec.json", "process.json"]
            if row["checked"]:
                required.append("receipt.json")
            for name in required:
                path = folder / name
                yield path.relative_to(out).as_posix(), path
            spec = read(folder / "spec.json")
            for module, expected in spec["pins"].items():
                path = Path(spec["root"]) / module
                assert digest(path) == expected
                label = f"sources/{panel}/{row['term']}/{module}"
                if label not in copied:
                    copied.add(label)
                    yield label, path

    directions = out.parent / "directions"
    for name in ["summary.csv", "timing.csv", "pooled.csv", "measurements.json", "informed.json",
                 "hard-audit.json", "verified.json", "coverage.ru.svg", "coverage.en.svg"]:
        yield "directions/" + name, directions / name
    for name in ("events", "shifts", "clips", "control"):
        yield "directions/" + name + ".ts", directions / "native" / name / "806311/G/src/subject.ts"

    here = Path(__file__).resolve().parent
    code = here.parents[1]
    for name in ("rerun/plain", "rerun/hint", "rerun/real", "rerun/clients", "directions"):
        for f in (code / name).rglob("*"):
            if f.is_file() and f.suffix in {".py", ".cjs", ".js", ".kt", ".patch"}:
                if f.suffix == ".py":
                    ast.parse(f.read_text(), filename=str(f))
                yield "code/" + f.relative_to(code).as_posix(), f
    yield "code/rerun/configure.sh", code / "rerun/configure.sh"
    yield "verify_plain.py", here / "verify_plain.py"


def main():
    out = Path(sys.argv[1]).resolve()
    bundle = out / "usvm-806-plain-pbt.zip"
    manifest = {}
    with ZipFile(bundle, "w", compression=ZIP_DEFLATED, compresslevel=4) as z:
        for name, path in files(out):
            assert name not in manifest and not name.startswith("/") and ".." not in Path(name).parts
            data = path.read_bytes()
            manifest[name] = sha256(data).hexdigest()
            z.writestr(name, data)
        for name in ("results.ru.md", "paper.en.md"):
            for link in re.findall(r'\]\(([^)]+)\)', (out / name).read_text()):
                assert link in manifest, (name, link)
        checks = "".join(f"{value}  {name}\n" for name, value in sorted(manifest.items()))
        z.writestr("SHA256SUMS", checks)
    with ZipFile(bundle) as z:
        assert set(z.namelist()) == set(manifest) | {"SHA256SUMS"}
        for name, data in manifest.items():
            assert sha256(z.read(name)).hexdigest() == data
    (out / (bundle.name + ".sha256")).write_text(digest(bundle) + "  " + bundle.name + "\n")
    print("Verified", len(manifest), "files", bundle.stat().st_size, "bytes")


if __name__ == "__main__":
    main()
