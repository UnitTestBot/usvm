"""Verify frozen requests, saved process records, engine selection and campaign digests."""
import argparse
from collections import Counter
import csv
import hashlib
import json
from pathlib import Path


def read(path):
    return json.loads(path.read_bytes())


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def rows(out, name, size):
    if name == "policy":
        jobs = read(out / name / "plan.json")["jobs"]
    else:
        jobs = [json.loads(line) for line in (out / name / "jobs.jsonl").read_bytes().splitlines()]

    assert len(jobs) == size
    seen = set()
    for job in jobs:
        folder = out / name / job.get("policy", "") / job["label"]
        assert folder not in seen
        seen.add(folder)
        yield folder, job


def inventory(out, name, size, engine):
    observations = []
    for folder, job in rows(out, name, size):
        process = read(folder / "process.json")
        assert process["label"] == job["label"]
        assert process["hintSha256"] == engine
        assert digest(folder / "request.json") == process["sha256"] == job["sha256"]
        request = read(folder / "request.json")
        artifact = folder / "campaign.json"
        record = dict(study=name, path=str(folder.relative_to(out)), mode=request["mode"],
                      requested=job.get("policy", "HINT") if request["mode"] == "COVERAGE_FEEDBACK" else "",
                      selector="", stop="", status="", wallMs=process["wallMs"],
                      watchdog=process["watchdog"], exit=process["exit"], campaign="")
        if not artifact.is_file():
            assert not process.get("campaignSha256")
            record["stop"] = "MISSING"
            observations.append(record)
            continue

        record["campaign"] = digest(artifact)
        assert record["campaign"] == process["campaignSha256"]
        result = read(artifact)["result"]
        assert result["mode"] == request["mode"]
        symbolic = result.get("symbolic") or {}
        record.update(stop=result["stop"], status=symbolic.get("status", ""))
        guide = symbolic.get("edgeGuidance")
        if guide:
            markers = [m for m in guide["diagnostics"] if m.startswith("Coverage selector: ")]
            assert len(markers) == 1 and record["requested"]
            label = markers[0]
            assert label.endswith("(requested {}, evidence {})".format(record["requested"], guide["evidenceStatus"]))
            record["selector"] = label.split()[2]
        observations.append(record)

    scored = read(out / (name + "-report") / "runs.json")
    if name == "real-extra":
        scored = [row for row in scored if row["arm"] in ("P", "H")]
    assert len(scored) == len(observations)
    assert Counter(r.get("campaignSha256") for r in scored) == Counter(r["campaign"] or None for r in observations)
    return observations


def check(out):
    build = read(out / "build.json")
    engine = build["updated"]["usvm-ts-pbt.jar"]
    assert build["default"] == "HINT"
    for name, expected in build["updated"].items():
        assert digest(out / "engine" / name) == expected
    sizes = {"real": 90, "real-extra": 90, "clients": 240, "matched-clients": 120,
             "external-clients": 35, "policy": 48}

    receipts = []
    summary = {}
    for name, size in sizes.items():
        records = inventory(out, name, size, engine)
        receipts.extend(records)
        summary[name] = dict(attempts=size, stop=Counter(r["stop"] for r in records),
                             active=Counter(r["selector"] or "unavailable" for r in records if r["requested"]),
                             watchdog=sum(r["watchdog"] for r in records))

    for name, size in (("directions/native", 36), ("directions/concrete", 48),
                       ("directions/partial", 36), ("latency", 18), ("latency-original", 18)):
        folder = out / name
        final = read(folder / "finish.json")
        assert final["plan"] == digest(folder / "plan.json") and len(final["logs"]) == size
        if name not in ("directions/partial", "directions/concrete"):
            path = folder if name != "directions/native" else folder.parent
            assert digest(path / "engine/usvm-ts-pbt.jar") == engine
        summary[name] = dict(attempts=size)
    for name in ("comparison", "continuation", "properties", "pilot"):
        assert digest(out / name / "engine/usvm-ts-pbt.jar") == engine
        assert (out / name / "summary.json").is_file()
        for path, expected in read(out / name / "summary.json").get("tables", {}).items():
            assert digest(out / name / path) == expected
    for file in ("verified.json", "partial-audit.json"):
        result = read(out / "directions" / file)
        assert result["ok"] and not result["errors"]
        summary[file] = dict(runs=result["checked"], calls=result["calls"])
    with (out / "attempts.csv").open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=receipts[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(receipts)
    (out / "verified-studies.json").write_text(json.dumps(summary, indent=2) + "\n")
    print("Process records verified", len(receipts), "missing campaigns", sum(not r["campaign"] for r in receipts))


if __name__ == "__main__":
    assert __debug__
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    check(parser.parse_args().output)
