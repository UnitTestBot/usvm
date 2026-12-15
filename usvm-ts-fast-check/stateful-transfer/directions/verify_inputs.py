"""Read-only audit of concrete.cjs input logs. Pass the study root or one run directory."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
import sys

try:
    import numpy as np
except ImportError:
    np = None


BOUNDS = {
    "events": [(1, 107892), (1, 172800000), (1, 3600000)],
    "control": [(1, 3600000)] * 3,
    "clips": [(0, 86400), (1, 2880), (0, 90000), (1, 3000), (0, 108000)],
    "shifts": [(0, 86400000), (60000, 3600000), (0, 86400000), (60000, 3600000), (0, 86400000)],
}
PHASES = ("pbt", "prefix", "replay", "mutation", "copy")
CHUNK = 262144


def require(condition, message):
    if not condition:
        raise ValueError(message)


def signature(name, args):
    """Encode feasible equality patterns, for either integers or NumPy columns."""
    if name == "events":
        frame, sample, ms = args
        ab = frame * 8008 == sample * 5
        bc = sample == ms * 48
        ac = frame * 1001 == ms * 30
        return 1 * ab + 2 * bc + 4 * ac
    if name == "control":
        a, b, c = args
        return 1 * (a == b) + 2 * (b == c) + 4 * (a == c)

    a, width, b, length, c = args
    if name == "clips":
        return 1 * ((a + width) * 25 == b * 24) + 2 * ((b + length) * 6 == c * 5)
    return 1 * (a + width == b) + 2 * (b + length == c)


def outcome(name, pattern):
    ab, bc, ac = (bool(pattern & bit) for bit in (1, 2, 4))
    if name in ("events", "control"):
        require(pattern in (0, 1, 2, 4, 7), "Non-transitive equality")
        branches = [ab, bc, ac, not ab, not (ac or bc)]
        value = pattern != 7
    else:
        # The else-if is skipped when the first merge succeeds.
        branches = [ab, None if ab else bc, ab, bc]
        value = pattern != 3
    mask = sum(1 << (2 * i + bit) for i, bit in enumerate(branches) if bit is not None)
    return str(mask), value


def groups(name, data, record, phase, original):
    """Return counts and first offsets for one block within a single phase."""
    bounds = BOUNDS[name]
    if np is None:
        counts, first = {}, {}
        for offset, args in enumerate(record.iter_unpack(data)):
            for x, (lo, hi) in zip(args, bounds):
                require(lo <= x <= hi, f"Outside {name} domain: {args}")
            copied = phase == "mutation" and args in original
            code = signature(name, args) + (8 if copied else 0)
            counts[code] = counts.get(code, 0) + 1
            first.setdefault(code, offset)
        return [(code, counts[code], first[code]) for code in counts]

    columns = np.frombuffer(data, dtype="<u4").reshape(-1, len(bounds)).T
    for column, (lo, hi) in zip(columns, bounds):
        require(column.min() >= lo and column.max() <= hi, f"Outside {name} domain")
    # All products fit uint32 after checking the domains. Compare complete
    # fixed-width records, including every argument, when identifying copies.
    codes = signature(name, columns)
    if phase == "mutation":
        raw = np.frombuffer(data, dtype=original.dtype)
        indices = original.searchsorted(raw).clip(max=len(original) - 1)
        codes += 8 * (original[indices] == raw)
    counts = np.bincount(codes)
    return [(int(k), int(counts[k]), int((codes == k).argmax())) for k in counts.nonzero()[0]]


def scan(path, result, prefix):
    name, arm = result["name"], result["arm"]
    record = struct.Struct("<" + "I" * len(BOUNDS[name]))
    calls = result["calls"]
    donated = result["donated"]
    require(type(calls) is int and calls >= prefix + len(donated), "Incomplete prefix or replay")
    require(path.stat().st_size == calls * record.size, "Truncated or oversized inputs.bin")
    require(arm in ("seeded", "holds") or not donated, "Unexpected donated inputs")

    digest = hashlib.sha256()
    phases, rows = {}, []
    with path.open("rb") as stream:
        head = stream.read(record.size * (prefix + len(donated)))
        initial = list(record.iter_unpack(head))
        packed = json.dumps(initial[:prefix], separators=(",", ":")).encode()
        require(hashlib.sha256(packed).hexdigest() == result["initial"], "Prefix digest mismatch")
        require([list(q) for q in initial[prefix:]] == donated, "Replay differs from donated inputs")
        original = set(initial)
        if np is not None:
            original = np.unique(np.frombuffer(head, dtype=f"V{record.size}"))

        stream.seek(0)
        start = 0
        segments = [("pbt", calls)] if arm == "P" else [
            ("prefix", prefix), ("replay", len(initial)), ("mutation", calls),
        ]
        for phase, end in segments:
            while start < end:
                size = min(CHUNK, end - start)
                data = stream.read(size * record.size)
                require(len(data) == size * record.size, "Truncated input block")
                digest.update(data)
                for code, count, offset in groups(name, data, record, phase, original):
                    label = "copy" if code & 8 else phase
                    mask, value = outcome(name, code & 7)
                    counts = phases.setdefault(label, {})
                    if mask not in counts:
                        args = list(record.unpack_from(data, offset * record.size))
                        rows.append(dict(phase=label, call=start + offset + 1, args=args,
                                         mask=int(mask), value=value))
                    counts[mask] = counts.get(mask, 0) + count
                start += size
        require(not stream.read(1), "Unexpected trailing input")

    rows.sort(key=lambda row: row["call"])
    require(phases == result["phases"], "Phase or mask counts differ")
    require(len(rows) == len(result["rows"]), "Incorrect number of first occurrences")
    previous = 0
    for row, saved in zip(rows, result["rows"]):
        other = {k: v for k, v in saved.items() if k != "ms"}
        require(other == row and type(other["value"]) is bool, f"Incorrect first occurrence: {row}")
        ms = saved["ms"]
        require(previous <= ms < result["limit"] and ms <= result["wall"], "Invalid observation time")
        previous = ms
        row["ms"] = ms
        if arm == "holds" and row["phase"] == "replay":
            require(row["value"], "Failing input donated as passing")

    active = "pbt" if arm == "P" else "mutation"
    total = 5 if name in ("control", "events") else 4
    saturated = len(phases.get(active, {})) == total
    require(result["saturated"] is saturated and result["hitLimit"] is (not saturated), "Invalid stop flags")
    if saturated:
        require(rows[-1]["phase"] == active and rows[-1]["call"] == calls, "Incorrect saturation point")
    else:
        require(result["wall"] >= result["limit"], "Stopped before deadline")
    return dict(calls=calls, sha256=digest.hexdigest(), phases=phases, rows=rows, saturated=saturated)


def verify(directory, plan):
    data = (directory / "result.json").read_bytes()
    result = json.loads(data)
    name, seed, arm = directory.parts[-3:]
    require((result["name"], str(result["seed"]), result["arm"]) == (name, seed, arm), "Run mismatch")
    require(arm in ("P", "F", "seeded", "holds"), "Unknown strategy")
    require(0 < result["limit"] == plan["budgets"][arm] and math.isfinite(result["wall"]), "Invalid budget")
    clock = directory / "clock.json"
    if clock.exists():
        require(json.loads(clock.read_bytes())["hash"] == hashlib.sha256(data).hexdigest(), "Result digest mismatch")
    checked = scan(directory / "inputs.bin", result, plan["prefix"])
    return dict(name=name, seed=int(seed), arm=arm, initial=result["initial"], **checked)


def audit(path):
    single = not (path / "plan.json").is_file()
    root = path.parents[2] if single else path
    raw = (root / "plan.json").read_bytes()
    plan = json.loads(raw)
    require(type(plan["prefix"]) is int and plan["prefix"] > 0, "Invalid prefix length")
    if single:
        directories = [path]
    elif "jobs" in plan:
        directories = [root / job["name"] / str(job["seed"]) / job["arm"] for job in plan["jobs"]]
        finish = json.loads((root / "finish.json").read_bytes())
        require(finish["plan"] == hashlib.sha256(raw).hexdigest(), "Study plan digest mismatch")
    else:
        directories = sorted(file.parent for file in root.glob("*/*/*/result.json"))
    require(directories and len(set(directories)) == len(directories), "No runs or duplicate jobs")

    runs, errors, prefixes = [], [], {}
    for directory in directories:
        try:
            row = verify(directory, plan)
            key = row["name"], row["seed"]
            require(prefixes.setdefault(key, row["initial"]) == row["initial"], "Different paired prefixes")
            runs.append(row)
        except (OSError, KeyError, TypeError, ValueError, struct.error) as error:
            errors.append(dict(path=str(directory), error=str(error)))
    return dict(ok=not errors, checked=len(runs), calls=sum(row["calls"] for row in runs),
                errors=errors, runs=runs)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path)
    try:
        report = audit(parser.parse_args().path.resolve())
    except (OSError, KeyError, TypeError, ValueError, IndexError) as exc:
        report = dict(ok=False, errors=[dict(error=str(exc))])
    print(json.dumps(report, separators=(",", ":")))
    sys.exit(0 if report["ok"] else 1)
