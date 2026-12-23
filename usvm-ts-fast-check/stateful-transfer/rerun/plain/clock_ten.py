"""Sensitivity analysis for #714. Retain the original study. Repeat both arms after a clock gap."""
import argparse
from datetime import datetime
from pathlib import Path
import json
import shutil

from ten import analyze, checked, collect, load, opened, save, verify

LIMIT_MS = 1000


def deltas(work, items):
    differences = {}
    for job, _ in items:
        path = work / job["label"] / "process.json"
        process = load(path)
        started = datetime.fromisoformat(process["started"]).timestamp()
        # The manifest's mtime approximates end time, including small postprocessing costs.
        differences[job["label"]] = round(1000 * (path.stat().st_mtime - started) - process["wallMs"], 3)
    return differences


def affected(work, items, plan):
    if plan.is_file():
        gaps = load(plan)["gapsMs"]
    else:
        gaps = deltas(work, items)
    assert set(gaps) == {j["label"] for j, _ in items}
    flagged = {(j["term"], j["seed"]) for j, _ in items if abs(gaps[j["label"]]) > LIMIT_MS}
    labels = [j["label"] for j, _ in items if (j["term"], j["seed"]) in flagged]
    assert len(labels) == 2 * len(flagged)
    return dict(gapsMs=gaps, limitMs=LIMIT_MS, repeat=labels)


def prepare(work, alternate, items, plan):
    alternate.mkdir()
    save(alternate / "clock.json", plan)
    for name in ("panel-local", "panel-upstream"):
        (alternate / name).symlink_to((work / name).resolve(), target_is_directory=True)
    for name in ("jobs.jsonl", "pins.json"):
        shutil.copyfile(work / name, alternate / name)
    for job, _ in items:
        folder = alternate / job["label"]
        original = work / job["label"]
        folder.parent.mkdir(exist_ok=True, parents=True)
        if job["label"] in plan["repeat"]:
            folder.mkdir()
            shutil.copyfile(original / "request.json", folder / "request.json")
        else:
            folder.symlink_to(original, target_is_directory=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path)
    parser.add_argument("root", type=Path)
    parser.add_argument("--stage", required=True, choices=("plan", "collect", "analyze"))
    args = parser.parse_args()
    root = args.root.resolve()
    source, work = root / "matched-clients", root / "plain/ten"
    alternate = root / "plain/ten_clock"
    engine = args.base.resolve() / "selectors/engine"
    jobs, cp, node, hint = verify(source, engine)
    with opened(args.base / "directions/real/usvm-pbt-study.zip") as z:
        original = list(checked(z, source, work, jobs))
        spec = affected(work, original, alternate / "clock.json")
        if args.stage == "plan":
            prepare(work, alternate, original, spec)
        assert spec == load(alternate / "clock.json")
        items = list(checked(z, source, alternate, jobs))
        repeats = [(j, req) for j, req in items if j["label"] in spec["repeat"]]
        assert all(not (alternate / j["label"]).is_symlink() for j, _ in repeats)
        assert items == original
        print("Additional attempts", len(repeats), flush=True)
        if args.stage == "collect":
            collect(repeats, source, alternate, engine, cp, node, hint, limit=None)
        elif args.stage == "analyze":
            gaps = deltas(alternate, repeats)
            save(alternate / "new_gaps.json", gaps)
            print("New gaps (ms)", gaps)
            analyze(z, alternate, engine, node, items, hint, alternate / "report")


if __name__ == "__main__":
    main()
