"""Generate portable tables and a self-contained local evidence bundle for the follow-up."""
import argparse
from pathlib import Path
import json

import completion
import discovery
import effort
import limits
import limits_score
import package_results as package
import stability
from launch import read, serialized, sha
from tables import csv_bytes

HERE = Path(__file__).resolve().parent
LOCAL = "usvm-806-limits-local.zip"
PUBLIC = "usvm-806-limits-tables.zip"


def plot(curves):
    raw = json.dumps(curves, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    template = (HERE / "curve.html").read_text()
    assert template.count("__SERIES__") == 1
    return template.replace("__SERIES__", raw.replace("<", r"\u003c")).encode()


def original_tables(bases):
    curves = discovery.analyze(bases)
    stable = stability.analyze(bases)
    work = effort.analyze(bases)
    finish = completion.analyze(bases)
    assert work["main"]["arms"]["G"]["total"] == stable["main"]["arms"]["G"]["total"]
    assert curves["scopes"]["all"]["n"] == stable["main"]["n"] == len(work["rows"])
    flat = [dict(scope=k, **p) for k,v in curves["scopes"].items() for p in v["curve"]]
    return {"curve.html":plot(curves), "curve.csv":csv_bytes(flat), "discovery.json":serialized(curves),
            "stability.json":serialized(stable), "effort.json":serialized(work),
            "projects.csv":csv_bytes(stable["projects"]), "matches.csv":csv_bytes(stable["matches"]),
            "effort.csv":csv_bytes(work["rows"]), "completion.json":serialized(finish),
            "completion.csv":csv_bytes(finish["rows"])}


def csv_records(rows):
    def field(value):
        if isinstance(value, list):
            return " ".join(value)
        return value

    keys = list(dict.fromkeys(k for row in rows for k in row))
    return csv_bytes([{k:field(r.get(k)) for k in keys} for r in rows])


def verify_limits(study):
    reference = study["reference"]
    for label in limits_score.FRESH:
        group = study["series"][label]
        for arm in "USG":
            data = group[arm]
            assert data["n"] == reference["n"] == sum(data["status"].values())
            assert data["denominator"] == reference["denominator"] and data["targetN"] == reference["targets"]
            assert "UNSUPPORTED" not in data["status"]
        g = group["G"]
        f = g["fallback"]
        assert f["deliveredBase"] == g["total"] - f["lateOutcomes"]
        assert f["deliveredTotal"] == f["deliveredBase"] + f["plus"]
        assert f["deliveredTargets"] == g["targets"] - f["lateTargets"] + f["goals"]
        assert f["deliveredTotal"] + f["remaining"] - f["beyondP"] == reference["arms"]["P"]["total"]
        assert f["affected"] <= f["verified"] <= f["triggered"] <= g["n"]
    for l, r in limits_score.PAIRS:
        left, right = (study["series"][k] for k in (l,r))
        for arm in "USG":
            changes = study["changes"][f"{l}-{r}"][arm]
            if left[arm]["n"] == right[arm]["n"]:
                assert right[arm]["total"] - left[arm]["total"] == changes["added"] - changes["lost"]
                assert right[arm]["targets"] - left[arm]["targets"] == changes["targetsAdded"] - changes["targetsLost"]
                assert sum(changes["fromUnknown"].values()) == left[arm]["status"].get("SOLVER_UNKNOWN", 0)
                assert sum(changes["transitions"].values()) == changes["n"]


def additional(bases):
    from limits_report import render

    files = original_tables(bases)
    study = limits_score.analyze(bases)
    verify_limits(study)
    files.update({"limits.json":serialized(study), "limits.csv":csv_records(study["rows"])})
    files["results.ru.md"] = render(json.loads(files["stability.json"]), json.loads(files["effort.json"]),
                                     json.loads(files["discovery.json"]), json.loads(files["completion.json"]), study).encode()
    assert all(b"/Users/" not in data and b"/private/tmp/" not in data for data in files.values())
    return files


def evidence(panels, old, files):
    for key, item in package.private_files(panels, old):
        if key == "LOCAL.txt":
            item += (
                "\nFollow-up verification, including original scoring, joint clocks and new tables:\n"
                "python3 -B rerun/projects/limits_bundle.py main extra verify\n"
                "python3 -B rerun/projects/test_campaign.py main\n"
                "python3 -B rerun/projects/test_limits.py main extra\n"
                "node rerun/projects/test_curve.cjs main/limits-v2\n"
                "Use the included receipts for offline recomputation. Executing the campaigns again needs "
                "the pinned HINT runtime, frontend, Node, Java and local paths from the original host.\n"
            ).encode()
        yield key,item
    for cohort, (base, _) in panels.items():
        plan = base / limits.ROOT / "plan.json"
        yield f"{cohort}/{limits.ROOT}/plan.json", plan
        for job in read(plan)["jobs"]:
            folder = base / job["label"]
            for name in ("request.json", "process.json", "clock.json", "stderr", "campaign.json"):
                path = folder / name
                if path.is_file():
                    yield f"{cohort}/{job['label']}/{name}", path
        for label in limits_score.FRESH:
            for path in sorted((base / limits.ROOT / label / "receipts").glob("*/*.json")):
                yield cohort + "/" + path.relative_to(base).as_posix(), path
    for name, data in sorted(files.items()):
        yield f"main/{limits.ROOT}/{name}", data


def main():
    if not __debug__:
        raise ValueError("Run without -O")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bases", nargs=2, type=Path)
    parser.add_argument("stage", choices=("curve", "pack", "verify"))
    args = parser.parse_args()
    bases = [p.resolve() for p in args.bases]
    out = bases[0] / limits.ROOT
    if args.stage == "curve":
        for name, value in original_tables(bases).items():
            package.same(out / name, value, check=False)
        return
    verify = args.stage == "verify"
    if verify:
        package.verify_hashes(bases[0].parent)
    panels = package.both(*bases, check=True)
    old = package.materials(panels, check=True)
    files = additional(bases)
    for name, data in files.items():
        package.same(out / name, data, check=verify)
    if not verify:
        package.pack(out / PUBLIC, sorted(files.items()))
        package.pack(out / LOCAL, evidence(panels, old, files))
        hashes = {f:sha((out / f).read_bytes()) for f in (LOCAL,PUBLIC)}
        package.same(out / "SHA256SUMS", package.hashes(hashes), check=False)
    print("Checked original panels, timeout controls, restart evidence and all derived files.")


if __name__ == "__main__":
    main()
