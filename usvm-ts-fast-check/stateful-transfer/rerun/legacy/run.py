"""Re-run one archived #806 section on fresh inputs with the rebuilt engine (SYMBOLIC_ONLY).

Example: python3 -B run.py continuation NEW_DIR --reference "$V" --stage collect
         python3 -B run.py continuation NEW_DIR --stage audit
The default 'all' collects, audits and writes the tables. Each section needs its own new directory.
"""
import argparse
from datetime import datetime, timezone
import os
from pathlib import Path
import shutil
import subprocess
import sys

from sources import ARCHIVES, PROBES, digest, prepare, read, require, save, verify_runtime, verify_setup


def now():
    return datetime.now(timezone.utc).isoformat()


def command(*args, output=None):
    print("+", *args, flush=True, file=sys.stderr)
    if output is None:
        subprocess.run(args, check=True)
    else:
        with output.open("wb") as stream:
            subprocess.run(args, check=True, stdout=stream)


def configure(receipt, out):
    for key in ("ARKANALYZER_DIR", "INTERVALTREE_DEBUG", "NODE_PATH", "PYTHONOPTIMIZE"):
        os.environ.pop(key, None)
    node = shutil.which("node")
    require(node, "Node.js is missing from PATH")
    version = subprocess.check_output([node, "--version"], text=True).strip()
    require(version == receipt["node"], f"Expected {receipt['node']}, got {version}")
    os.environ["PATH"] = str(Path(node).resolve().parent) + os.pathsep + os.environ["PATH"]
    os.chdir(out)


def plans_match(out, plans):
    for file, expected in plans.items():
        actual = read(out / file)
        changed = [key for key in actual.keys() | expected.keys() if actual.get(key) != expected.get(key)]
        require(actual == expected, f"Unexpected {file} settings: {changed}")


def continuation(out):
    base = out / "stateful-transfer"
    command("node", base / "pilot.cjs", "--study", out / "study")
    command("node", out / "all-observations.cjs", "run", base, out / "study", out / "sensitivity")
    # The driver reads its parent's freshly frozen plan and sensitivity receipt.
    command("node", out / "next-seed.cjs", base, out / "next-seed")


def properties(out):
    laws = out / "stateful-transfer/laws"
    command("node", laws / "study.cjs", out / "series")
    for variant in PROBES:
        command("node", laws / "editor-probe.cjs", "run", out / "probe", variant)


def comparison(out):
    command("node", out / "stateful-transfer/contrast/series.cjs", out / "study")


def campaigns(out, section):
    requests = sorted(out.rglob("request.json"))
    expected = {"continuation": 44, "properties": 28, "comparison": 20}[section]
    if section == "comparison":
        logs = read(out / "study/finish.json")["logs"]
        expected -= sum(item["arm"] == "symbolic" and item["status"] == "prefix" for item in logs)
    rows = []
    for file in requests:
        request = read(file)
        require(request["mode"] == "SYMBOLIC_ONLY", f"Unexpected search mode: {file}")
        require(request["solverType"] == "YICES" and request["solverTimeoutMillis"] == 250, f"Solver: {file}")
        campaign = file.with_name("campaign.json")
        row = dict(path=str(file.parent.relative_to(out)), seed=request["configuration"]["seed"],
                   request=digest(file.read_bytes()))
        if campaign.is_file():
            result = read(campaign)["result"]
            symbolic = result.get("symbolic") or {}
            require(result["mode"] == request["mode"] and symbolic.get("edgeGuidance") is None,
                    f"Unexpected coverage feedback: {campaign}")
            row.update(campaign=digest(campaign.read_bytes()), status=symbolic.get("status"), stop=result["stop"])
        rows.append(row)
    return dict(expected=expected, requests=len(rows), published=sum("campaign" in row for row in rows), rows=rows)


def collect(section, out, receipt, plans):
    paths = {key: Path(value) for key, value in receipt["paths"].items()}
    require(paths["USVM_ENGINE"] == out / "engine", "Use the original collection directory")
    verify_runtime(paths, read(out / "runtime.json"))
    os.environ.update(receipt["paths"])
    save(out / "started.json", dict(section=section, started=now(), engine=read(out / "runtime.json")["engine"]))
    {"continuation": continuation, "properties": properties, "comparison": comparison}[section](out)

    plans_match(out, plans)
    verify_setup(out, section)
    verify_runtime(paths, read(out / "runtime.json"))
    counts = campaigns(out, section)
    save(out / "collected.json", dict(section=section, finished=now(), attempts=counts))
    print(section, counts["requests"], "requests,", counts["published"], "published campaigns", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("section", choices=list(ARCHIVES))
    parser.add_argument("out", type=Path, help="Fresh directory for this section")
    parser.add_argument("--reference", type=Path, help="Directory containing the three original archive folders")
    parser.add_argument("--stage", choices=("all", "prepare", "collect", "audit"), default="all")
    args = parser.parse_args()
    section, out = args.section, args.out.resolve()

    if args.stage in ("prepare", "all") or (args.stage == "collect" and not out.exists()):
        if not args.reference:
            parser.error("Supply --reference for a new run")
        prepare(section, args.reference.resolve(), out)

    receipt, plans = verify_setup(out, section)
    if args.stage == "prepare":
        print("Prepared", section, "in", out)
        return

    configure(receipt, out)
    if args.stage in ("collect", "all"):
        collect(section, out, receipt, plans)
    if args.stage in ("audit", "all"):
        from reports import audit
        plans_match(out, plans)
        saved = read(out / "collected.json")
        attempts = campaigns(out, section)
        require(saved["section"] == section and attempts == saved["attempts"], "Collection changed")
        require(attempts["published"] == attempts["requests"] == attempts["expected"],
                "Incomplete campaign files. See collected.json for all fresh attempts")
        audit(section, out, command)


if __name__ == "__main__":
    main()
