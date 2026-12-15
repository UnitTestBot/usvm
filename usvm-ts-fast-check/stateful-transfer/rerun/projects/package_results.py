"""Build an aggregate-only supplement and a private local archive with replay evidence."""
import argparse
from pathlib import Path
import sys
import tempfile
import zipfile

import audit
import crosscheck
import restart
import retest
from compare import summarize
from launch import read, serialized, sha
from tables import for_paper

HERE = Path(__file__).resolve().parent
SCRIPTS = ("ablation/collect.py", "ablation/controls.py", "coverage/campaign.py", "coverage/install_batch.py")
COMMON = ("bodies.json", "bodies.log", "bodies.check.log", "template.json", "campaign_checks.py",
          "dependencies.json", "direct.cjs", "guarded.cjs", "selection.json", "families.json", "scopes.json",
          "preflight.log", "scan.log", "candidates.jsonl", "trials.json", "results.json", "independent.json")
LOCAL_ZIP = "usvm-806-projects-local.zip"
TABLE_ZIP = "usvm-806-projects-tables.zip"


def same(path, data, *, check):
    if check or path.exists():
        assert path.read_bytes() == data, path
    else:
        path.parent.mkdir(exist_ok=True, parents=True)
        with path.open("xb") as stream:
            stream.write(data)


def score(base, *, check):
    trials = audit.evaluate(base)
    same(base / "trials.json", serialized(trials), check=check)
    summary = summarize(base, trials)
    independent = crosscheck.verify(base, summary)
    assert independent["complete"]
    same(base / "results.json", serialized(summary), check=check)
    same(base / "independent.json", serialized(independent), check=check)
    return summary


def both(primary, extra, *, check):
    panels = {cohort: (base, score(base, check=check)) for cohort, base in (("main", primary), ("extra", extra))}
    p, e = panels["main"][1], panels["extra"][1]
    assert p["sample"]["attempted"] == 315 and e["sample"]["attempted"] == 66
    assert p["pooled"]["denominator"] == 354 and p["pooledFiles"]["denominator"] == 406
    assert read(primary / "families.json")["counts"]["previousProjects"] == 14
    assert read(extra / "families.json")["counts"]["previousProjects"] == 119
    for base in (primary, extra):
        overlap = read(base / "families.json")["overlap"]
        assert not any(overlap[key] for key in ("projects", "modules", "bodies", "alpha", "normalized"))
    for key in ("seeds", "batch", "classpath", "frontendSha256", "hintSha256", "node", "java", "adapter", "lanes"):
        assert read(primary / "bodies.json")[key] == read(extra / "bodies.json")[key], key
    for key in ("guarded.cjs", "direct.cjs", "campaign_checks.py", "template.json"):
        assert (primary / key).read_bytes() == (extra / key).read_bytes()
    for base, summary in panels.values():
        result = restart.analyze(base, summary, read(base / "trials.json"))
        assert result == read(base / "restart.json")
        summary["restart"] = result
        limit = retest.analyze(base, read(base / "trials.json"))
        assert limit == read(base / "solver1000/results.json")
        summary["retest"] = limit
    return panels


def materials(panels, *, check):
    import article
    primary = panels["main"][0]
    files = for_paper(panels)
    files.update(article.render(panels))
    for name, data in files.items():
        assert b"/Users/" not in data and b"/private/tmp/" not in data, name
        same(primary / name, data, check=check)
    return files


def evidence(base):
    extra = ("exclude.json", "iccq.jsonl", "npm.jsonl") if (base / "exclude.json").exists() else (
        "modules.json", "modules.log", "modules.check.log")
    for name in (*COMMON, *extra, "restart.cjs", "restart.json", "solver1000.log", "solver1000/plan.json",
                 "solver1000/results.json"):
        yield name, base / name
    for folder in ("subjects", "receipts", "preflight", "node_modules", "licenses", "restarts", "solver1000/receipts"):
        for path in sorted((base / folder).rglob("*")):
            if path.is_file() and path.name != ".DS_Store":
                yield path.relative_to(base).as_posix(), path
    for wave in ("modules", "bodies", "solver1000/plan"):
        if not (base / (wave + ".json")).exists():
            continue
        plan = read(base / (wave + ".json"))
        for job in plan["jobs"]:
            folder = base / job["label"]
            for name in ("request.json", "process.json", "stderr", "result.json", "campaign.json"):
                path = folder / name
                if path.is_file():
                    yield path.relative_to(base).as_posix(), path


def private_files(panels, tables):
    yield "LICENSE", HERE.parents[3] / "LICENSE"
    for name in SCRIPTS:
        yield "rerun/" + name, HERE.parent / name
    for path in sorted(HERE.iterdir()):
        if path.suffix in (".py", ".html", ".cjs"):
            yield "rerun/projects/" + path.name, path
    for cohort, (base, _) in panels.items():
        for name, path in evidence(base):
            yield cohort + "/" + name, path
    for name, data in sorted(tables.items()):
        yield "main/" + name, data
    yield "LOCAL.txt", (
        "Private research material. Upstream redistribution rights have not been established for all subjects.\n"
        "This archive contains local paths, diagnostic logs, library excerpts and third-party notices.\n"
        "For offline scoring with Python 3.10 or newer from the unpacked root, run\n"
        "python3 -B rerun/projects/package_results.py main extra verify\n"
        "For native replay use the pinned Node 22.23.1 and a directory containing node_modules/typescript 5.9.2.\n"
        "The original Node executable path is in template.json. No Java runtime or npm installation is bundled.\n"
    ).encode()


def hashes(values):
    return "".join(f"{digest}  {name}\n" for name, digest in sorted(values.items())).encode()


def pack(path, files):
    digests = {}
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        new = Path(tmp) / path.name
        with zipfile.ZipFile(new, "x", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as z:
            for name, value in files:
                assert not Path(name).is_absolute() and ".." not in Path(name).parts and name not in digests
                if isinstance(value, Path):
                    assert not value.is_symlink(), value
                    value = value.read_bytes()
                digests[name] = sha(value)
                info = zipfile.ZipInfo(name)
                z.writestr(info, value, compress_type=zipfile.ZIP_DEFLATED)
            z.writestr(zipfile.ZipInfo("SHA256SUMS"), hashes(digests), compress_type=zipfile.ZIP_DEFLATED)
        with zipfile.ZipFile(new) as z:
            assert set(z.namelist()) == set(digests) | {"SHA256SUMS"}
            assert z.read("SHA256SUMS") == hashes({k: sha(z.read(k)) for k in digests})
        if path.exists():
            assert sha(path.read_bytes()) == sha(new.read_bytes()), path
        else:
            new.rename(path)
    print(path, len(digests), sha(path.read_bytes()), flush=True)


def verify_hashes(root):
    for line in (root / "SHA256SUMS").read_text().splitlines():
        digest, name = line.split("  ", 1)
        assert not Path(name).is_absolute() and ".." not in Path(name).parts
        assert sha((root / name).read_bytes()) == digest, name


def main():
    if not __debug__:
        raise ValueError("Run without -O")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("primary", type=Path)
    parser.add_argument("extra", type=Path)
    parser.add_argument("stage", choices=("score", "report", "pack", "verify"))
    args = parser.parse_args()
    primary, extra = args.primary.resolve(), args.extra.resolve()
    if args.stage == "verify":
        verify_hashes(primary.parent)
    panels = both(primary, extra, check=args.stage in ("pack", "verify"))
    if args.stage != "score":
        files = materials(panels, check=args.stage in ("pack", "verify"))
    if args.stage == "pack":
        pack(primary / TABLE_ZIP, sorted(files.items()))
        pack(primary / LOCAL_ZIP, private_files(panels, files))
        checksums = {f: sha((primary / f).read_bytes()) for f in (LOCAL_ZIP, TABLE_ZIP)}
        same(primary / "SHA256SUMS", hashes(checksums), check=False)
    kept = sum(s["main"]["n"] for _,s in panels.values())
    print(f"Verified 381 scheduled trials, retained {kept} after the paired exclusion.", flush=True)


if __name__ == "__main__":
    main()
