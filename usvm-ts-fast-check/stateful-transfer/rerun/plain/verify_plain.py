"""Offline check of reported effects. Run from the archive root with Python 3.9+."""
from collections import Counter, defaultdict
import csv
from hashlib import sha256
import json
from pathlib import Path
import struct
import sys


def load(file):
    return json.loads(file.read_bytes())


def digest(file):
    return sha256(file.read_bytes()).hexdigest()


def direction_check(directory):
    data = load(directory / "measurements.json")
    summary = {(r["group"], r["arm"]): r for r in csv.DictReader((directory / "summary.csv").open())}
    assert data["budget"] == 15000
    for cohort in ("hard", "all"):
        for arm in ("P", "F", "G", "S", "PS"):
            runs = [r for r in data["runs"] if r["arm"] == arm and (cohort == "all" or r["name"] != "control")]
            observed, patterns, violations, calls, full = 0, 0, 0, 0, 0
            properties = set()
            assert len(runs) == (9 if cohort == "hard" else 12)
            assert len({(r["name"], r["seed"]) for r in runs}) == len(runs)
            for run in runs:
                bits = 0
                assert not run.get("error")
                for event in run["rows"]:
                    assert 0 <= event["ms"] <= data["budget"]
                    bits |= event["mask"]
                observed += bin(bits).count("1")
                patterns += len({event["mask"] for event in run["rows"]})
                calls += run.get("calls", 0)
                full += 2 * data["total"][run["name"]]
                if any(not e["value"] for e in run["rows"]):
                    properties.add(run["name"])
                    violations += 1
                    if arm in ("G", "S", "PS"):
                        assert run["confirmation"] == "CONFIRMED_PROPERTY_VIOLATION"
            expected = summary[cohort, arm]
            assert [full, observed, patterns, violations] == [
                int(expected[k]) for k in ("branches", "outcomes", "combinations", "false_n")]
            print(cohort, arm, "outcomes", observed, "/", full, "counterexamples", violations,
                  "properties", len(properties), "concrete inputs", calls)


def direct_check(root, name):
    path = root / name
    plan = load(path / "plan.json")
    assert plan["budget"] == 18000
    raw = load(path / "runs.json")
    records = {r["label"]: r for r in raw}
    assert len(records) == len(raw) == len(plan["jobs"])
    for job in plan["jobs"]:
        folder = path / job["label"]
        record = records[job["label"]]
        process = load(folder / "process.json")
        assert process["result"] == digest(folder / "result.json")
        assert process["request"] == job["sha256"]
        if not record["checked"]:
            assert process["exit"] != 0
            continue

        attempt = load(folder / "result.json")
        receipt = load(folder / "receipt.json")
        assert process["exit"] == 0 and attempt["runs"] == record["counts"]["pbt"]
        assert record["seed"] == attempt["seed"] == job["seed"]
        assert attempt["conditions"] == receipt["conditions"]
        assert record["denominator"] == 2 * len(receipt["conditions"])
        prefix = attempt["prefix"]
        bits = b"".join(struct.pack(">d", x) for xs in prefix for x in xs)
        assert len(prefix) == 160 and sha256(bits).hexdigest() == record["prefix"] == attempt["digest"]
        groups = {g["name"]: g for g in receipt["groups"]}
        assert all(not g["failures"] and not g["rejected"] for g in groups.values())
        assert groups["prefix"]["branches"] == record["prefixBranches"]
        assert groups["default100"]["branches"] == record["standardBranches"]
        first, hit = {}, None
        for event in attempt["discoveries"]:
            group = groups[str(event["index"])]
            assert event["branches"] == group["branches"]
            assert event["hit"] == bool(group["hits"])
            assert attempt["ready"] <= event["at"] <= attempt["lastAt"] <= plan["budget"]
            for site in event["branches"]:
                first.setdefault(site, event["at"])
            if event["hit"] and hit is None:
                hit = event["at"]
        assert first == record["firstTimes"] and sorted(first) == record["branches"]
        assert hit == attempt["targetAt"] and (hit is not None) == record["hit"]
    return raw


def check_data(root):
    comparison = load(root / "comparison.json")
    csv_pairs = list(csv.DictReader((root / "pairs.csv").open()))
    assert len(csv_pairs) == 168
    panels = (("eight", 348, "fast"), ("ten", 248, "direct_ten"), ("ten_clock", 248, "direct_clock"))
    for panel, full, native in panels:
        folder = root / panel
        records = load(folder / "report/runs.json")
        pairs = defaultdict(dict)
        for row in records:
            key = row["term"], row["seed"]
            assert row["arm"] not in pairs[key]
            pairs[key][row["arm"]] = row
            campaign = folder / row["label"]
            proc = load(campaign / "process.json")
            assert digest(campaign / "request.json") == proc["sha256"]
            if proc.get("campaignSha256"):
                assert digest(campaign / "campaign.json") == proc["campaignSha256"] == row["campaignSha256"]
            else:
                assert not row["checked"]

        direct = "direct_ten" if native == "direct_clock" else native
        for row in direct_check(root, direct):
            pairs[row["term"], row["seed"]]["D"] = row
        expected = 24 if panel == "eight" else 30
        assert len(pairs) == expected and all(set(p) == set("PGD") for p in pairs.values())
        assert set(Counter(k[0] for k in pairs).values()) == {3}
        for name, kind in ((panel, "P"), (native, "D")):
            subset = [r for r in csv_pairs if r["panel"] == name]
            assert len(subset) == expected
            assert sum(int(r["denominator"]) for r in subset) == 3 * full
            for count_type in ("trials", "union"):
                for field in ("branches", "target"):
                    sets = {"P": set(), "G": set()}
                    for (term, seed), pair in pairs.items():
                        for arm, key in (("P", kind), ("G", "G")):
                            r = pair[key]
                            if not r["checked"]:
                                continue
                            items = r["branches"] if field == "branches" else (["target"] if r["hit"] else [])
                            for x in items:
                                sets[arm].add((term, seed, x) if count_type == "trials" else (term, x))
                    stats = comparison[name]["scheduled"][field][count_type]
                    left, right = sets["P"], sets["G"]
                    assert len(left) == stats["p"] and len(right) == stats["g"]
                    assert len(left - right) == stats["lost"] and len(right - left) == stats["gained"]
                    total = full if field == "branches" else expected // 3
                    assert stats["denominator"] == total * (3 if count_type == "trials" else 1)
            print(name, expected, "pairs verified")


def main():
    assert __debug__
    root = Path(sys.argv[1] if len(sys.argv) > 1 else ".").resolve()
    manifest = root / "SHA256SUMS"
    if manifest.exists():
        for line in manifest.read_text().splitlines():
            expected, relative = line.split("  ", 1)
            assert digest(root / relative) == expected, relative
    check_data(root)
    direction_check(root / "directions")


if __name__ == "__main__":
    main()
