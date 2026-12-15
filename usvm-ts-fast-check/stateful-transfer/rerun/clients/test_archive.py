"""Offline scorer regression only. Use #714's old native receipts. Never produce a fresh-run report."""
import argparse
import gzip
import json
from pathlib import Path

import analyze_external
import external
from analyze import admitted, checker, score, summary
from paired import summarize as paired_summary
from study import BASE, WAVES, opened, paired_schedule, read, schedule


def check_archive(path, *, paired=False):
    directory = Path(__file__).resolve().parent
    with opened(path) as z, checker(z, directory) as (checks, _):
        scores = {}
        panels = [f"paired/{wave}" for wave in WAVES] if paired else [p for ps in WAVES.values() for p in ps]
        for panel in panels:
            for item in read(z, panel + "/scores.json"):
                scores[panel, item["id"], item["seed"], item["mode"]] = item

        rows, receipts = [], {}
        requests = paired_schedule(z) if paired else schedule(z)
        for job, original in requests:
            panel, term = job["panel"], job["term"]
            old = scores[panel, term, job["seed"], job["mode"]]
            if (panel, term) not in receipts:
                observed = read(z, f"{panel}/audit/{term}/receipts.json")
                receipts[panel, term] = {g["name"]: g for g in observed["groups"]}

            artifact = json.loads(gzip.decompress(z.read(BASE + job["label"] + "/campaign.json.gz")))
            row = dict(job, project=old["project"])
            streams = admitted(checks, original, artifact, row)
            # The original display table counted only completed inputs.
            streams.pop("crossing", None)
            score(row, streams, receipts[panel, term])
            assert (row["hit"], row["branches"], row["strict"]) == (old["hit"], old["branches"], old["strict"])
            rows.append(row)

        if paired:
            check_paired(z, rows)
            return

        for wave, name in zip(WAVES, ("principal", "replication")):
            archived = read(z, f"tables/{name}.json")["metrics"]
            subset = [r for r in rows if r["wave"] == wave]
            assert len(subset) == 120
            actual = summary(subset)
            for cohort, ref in (("allAttempts", "overall"), ("matched", "matched")):
                for field, metric in (("branches", "branches"), ("hit", "target")):
                    reference = archived[metric][ref]
                    observed = actual[cohort][field]
                    assert actual[cohort]["pairs"] == reference["n"]
                    assert observed["counts"] == reference["counts"]
                    assert observed["pooled"] == reference["unique"]
                    for code in ("GP", "GS", "GU", "SP", "GB", "SB"):
                        diff = observed["contrast"][code[0] + "-" + code[1]]
                        assert diff["added"] == reference[code]["gain"] and diff["lost"] == reference[code]["loss"]
            print("Historical regression only", wave, actual["matched"]["pairs"], actual["matched"]["branches"]["counts"])


def check_paired(z, rows):
    reference = read(z, "tables/paired-summary.json")
    actual = paired_summary(rows)
    assert actual["unmatched"] == reference["unmatched"]
    assert actual["leaveOneProjectOut"] == reference["leaveOneProjectOut"]
    for wave in WAVES:
        for field in ("target", "branches"):
            assert actual["prefixes"][wave][field] == reference["prefixes"][wave][field]
    for arm, stats in reference["arms"].items():
        for field, value in stats.items():
            assert actual["arms"][arm][field] == value

    def verify(result, expected):
        for field in ("n", "target", "branches"):
            assert result[field] == expected[field], (field, result[field], expected[field])

    for cohort in ("all", "matched", "strict"):
        verify(actual[cohort], reference[cohort])
    for group in ("cases", "projects"):
        for name, expected in reference[group].items():
            verify(actual[group][name], expected)

    print("Historical regression only, paired", actual["matched"]["n"], actual["matched"]["branches"])
    # A shortened G prefix removes the entire quartet only from matched cohorts.
    short = next(row for row in rows if row["arm"] == "G")
    short["counts"]["pbt"] = 159
    incomplete = paired_summary(rows)
    assert incomplete["all"] == actual["all"] and incomplete["matched"]["n"] == 29


def check_external(path):
    directory = Path(__file__).resolve().parent
    with opened(path) as study, external.archive(study) as z:
        def campaign(job, original, row):
            return original, external.read(z, job["label"] + "/campaign.json")

        def receipt(term, spec):
            data = external.read(z, "receipts/" + term + ".json")
            assert data["target"] == spec["target"] and data["positive"]["hit"]
            return {g["name"]: g for g in data["groups"]}

        with checker(z, directory, base="") as (checks, _):
            rows, effects = analyze_external.audit(z, checks, campaign, receipt)
        reference = {(r["slug"], r["arm"]): r for r in external.read(z, "outcomes.json")}
        for row in rows:
            old = reference.pop((row["term"], row["variant"]))
            assert row["checked"] and old.get("rejected", 0) == old.get("failures", 0) == 0
            for field in ("status", "stop", "hit", "branches", "late"):
                assert row[field] == old[field], (row["label"], field)
            assert row["firstByPhase"] == old.get("first", {})
            assert row["elapsedMs"] == old["ms"] and row["omissions"] == old["omitted"]
            for field in ("pbt", "symbolic", "crossing"):
                assert row["counts"].get(field, 0) == old[field]
        assert not reference
        expected = {(e["slug"], e["sampler"]): e for e in external.read(z, "effects.json")}
        assert {(e["slug"], e["sampler"]): e for e in effects} == expected
        observed = analyze_external.report(rows, effects)
        assert observed["sharedU"] == dict(attempts=5, hits=1, misses=1, noInput=3, unavailable=0)
        for wave in WAVES:
            counts = observed[wave]["matched"]["branches"]["counts"]
            assert counts == dict(B=73, P=73, U=24, S=73, G=73)
            print("Historical regression only, #741", wave, counts)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("study", type=Path)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--paired", action="store_true")
    group.add_argument("--external", action="store_true")
    args = parser.parse_args()
    if args.external:
        check_external(args.study)
    else:
        check_archive(args.study, paired=args.paired)
