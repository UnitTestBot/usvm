"""Run the independent native observers, then retain their inputs for portable analysis."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from ablation import score_ten as ten, score_eight_panel as eight
from clients import study


def read(path):
    return json.loads(path.read_bytes())


def save(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.exists():
        assert path.read_bytes() == data, path
    else:
        path.write_bytes(data)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def prepare(plain, base):
    archives = plain.parents[1] / "directions" / "real"
    dest = base / "observer"
    with study.opened(archives / "usvm-pbt-study.zip") as z:
        save(dest / "manifest.json", z.read(study.BASE + "paired/source/manifest.json"))
        for name in z.namelist():
            path = Path(name)
            if name.startswith(study.BASE + "panel-") and path.name.startswith("LICENSE"):
                save(base / "subjects/ten" / path.parent.name / path.name, z.read(name))
        for name in ("campaign_checks.py", "replay.cjs"):
            save(dest / name, z.read(study.BASE + name))
    with eight.archive(archives / "usvm-real-classes-v2.zip") as z:
        for name in z.namelist():
            path = Path(name)
            if name.startswith(("coords/subjects/", "panel/subjects/")) and path.name == "LICENSE.upstream":
                save(base / "subjects/eight" / path.parent.name / path.name, z.read(name))
        for name in ("campaign_checks.py", "guarded.cjs", "clients.py", "inputs.py", "paths.py",
                     "oracles.py", "panel/selection.json", "coords/selection.json", "package-lock.json",
                     "ts/package-lock.json", "panel/targets.json", "coords/targets.json", "usvm/LICENSE"):
            save(dest / name, z.read(name))

    for job in read(base / "plan.json")["jobs"]:
        if job["arm"] != "G":
            continue
        request = read(base / job["label"] / "request.json")
        for pin in request["configuration"]["inputExportRequest"]["sources"]:
            name = Path(pin["module"])
            assert not name.is_absolute() and ".." not in name.parts
            src = Path(request["sourceRoot"]) / name
            assert sha(src) == pin["sha256"]
            save(base / "subjects" / job["panel"] / job["term"] / name, src.read_bytes())


def run(plain, base, panel):
    jobs = [j for j in read(base / "plan.json")["jobs"] if j["panel"] == panel]
    observer = ten if panel == "ten" else eight
    rows = observer.audit(plain, base, jobs, base / "receipts")
    for row in rows:
        if panel == "eight" and row["checked"]:
            row["receiptSha256"] = sha(base / "receipts" / row["label"] / "receipt.json")
        if not row["checked"]:
            print(row["label"], row["error"], flush=True)

    study.save(base / (panel + ".json"), rows)
    print(panel, len(rows), "checked", sum(r["checked"] for r in rows), "strict", sum(r["strict"] for r in rows),
          Counter(r["status"] for r in rows), flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("plain", type=Path)
    ap.add_argument("base", type=Path)
    ap.add_argument("--stage", choices=("prepare", "ten", "eight"), required=True)
    args = ap.parse_args()
    if not __debug__:
        raise RuntimeError("Run without -O")
    if args.stage == "prepare":
        prepare(args.plain.resolve(), args.base.resolve())
    else:
        run(args.plain.resolve(), args.base.resolve(), args.stage)


if __name__ == "__main__":
    main()
