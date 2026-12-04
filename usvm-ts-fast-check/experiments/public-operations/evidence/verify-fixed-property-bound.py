"""Recompute the fixed-property coverage ceiling for the frozen original panel."""
import argparse
from fractions import Fraction
from itertools import product
import json
from pathlib import Path
import shutil
import struct
import sys
from tempfile import TemporaryDirectory

EVIDENCE = Path(__file__).resolve().parent
sys.path.insert(0, str(EVIDENCE.parent))
from run import HERE, load, original_sources, prepare, replay

DIGIT_ZERO = (0x30, 0x660, 0x966, 0xE50, 0x1D7CE)
LOIANE = {
    "loiane-linked-list-unicode-remove",
    "loiane-doubly-linked-list-unicode-remove",
    "loiane-circular-linked-list-unicode-remove",
}
EXCLUDED_MEMBERS = {
    "multi-algorithms-circular-queue": set(),
    "multi-algorithms-doubly-list": {"reverse", "toArray"},
    "multi-algorithms-singly-list": set(),
    "real-mailbox-fifo": {"clear"},
    "sup-flatqueue-three-priorities": {"clear", "peek", "peekValue", "shrink"},
    "vscode-position-order-update": {"equals", "delta", "clone", "toString", "lift", "isIPosition", "toJSON"},
}
RANGE = "vscode-range-same-line-intersection"


def representatives(slug, domains):
    if slug == "algorithms-bst-unicode-zero":
        require(domains == [integer_domain(0, 0x10FFFF)], f"Changed BST domain: {domains}")
        return [(0,)] + [(value,) for point in DIGIT_ZERO for value in (point, point + 1)]
    if slug in LOIANE:
        require(domains == [integer_domain(0, 0x10FFFF)], f"Changed list domain: {domains}")
        return [(value,) for value in (0, *DIGIT_ZERO)]
    if slug == "mathjax-bbox":
        require(domains == [integer_domain(-2_000_000, 2_000_000)] * 3, f"Changed BBox domains: {domains}")
        return list(product((-1_000_000, 0, 1), repeat=3))
    return []


def integer_domain(low, high):
    return {"kind": "integer", "min": low, "max": high}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def replay_representatives(options, case, counted, args, folder):
    inputs = [
        {
            "inputs": [
                {"kind": "number", "value": "finite", "bits": struct.pack(">d", value).hex()}
                for value in values
            ],
            "admission": "ADMITTED",
            "outcome": "HOLDS",
        }
        for values in args
    ]
    batch = {"id": "bound", "inputs": inputs}
    result = replay(options, case, counted, batch, folder)
    require(result["verified"] == len(inputs) and result["failed"] == 0,
            f"Representative replay incomplete for {case['id']}: {result['verified']}/{len(inputs)}")
    return set(result["ids"])


def verify(options, work):
    baseline = load(EVIDENCE / "original-panel.json")
    cases = load(HERE / "manifest.json")["cases"]
    recipes = load(HERE / "class-recipes.json")
    rows = []
    subjects = [row["subject"] for row in baseline["classes"]]
    require(len(subjects) == len(set(subjects)) == 12 and set(subjects) == set(cases) == set(recipes),
            "Panel, manifest and recipe subjects differ")
    for baseline_row in baseline["classes"]:
        slug = baseline_row["subject"]
        folder = work / slug
        case = original_sources(cases[slug], folder / "sources", options.source_cache)
        require(case["sourceSha256"] == baseline_row["sources"], f"Panel source mismatch for {slug}")
        counted = prepare(case, recipes[slug])
        statements = counted["universe"]["statements"]
        universe = {statement["id"] for statement in statements}
        total = baseline_row["totalStatements"]
        pbt = set(baseline_row["pbtStatements"])
        require(len(universe) == len(statements) == total, f"Statement denominator mismatch for {slug}")
        require(len(pbt) == baseline_row["runs"]["pbt"]["covered"], f"PBT count mismatch for {slug}")

        domains = [parameter["domain"] for parameter in case["property"]["inputs"]]
        args = representatives(slug, domains)
        if args:
            cap = replay_representatives(options, case, counted, args, folder)
        elif slug == RANGE:
            cap = {statement["id"] for statement in statements
                   if statement["memberName"] in {"constructor", "intersectRanges"}}
        else:
            cap = {statement["id"] for statement in statements
                   if statement["memberName"] not in EXCLUDED_MEMBERS[slug]}

        require(pbt <= cap <= universe, f"Invalid statement ceiling for {slug}")
        for arm in ("guided", "sequential"):
            run = baseline_row["runs"][arm]
            observed = (pbt - set(run["missedFromPbt"])) | set(run["addedToPbt"])
            require(len(observed) == run["covered"] and observed <= cap,
                    f"{arm} coverage contradicts the ceiling for {slug}")
        rows.append(dict(subject=slug, representatives=len(args), pbt=len(pbt), cap=len(cap), total=total))

    mean_bound = sum(Fraction(100 * (row["cap"] - row["pbt"]), row["total"]) for row in rows) / len(rows)
    return dict(classes=rows, meanBoundFraction=str(mean_bound), meanBoundPp=float(mean_bound))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adapter", required=True, type=Path, help="Built adapter with its Node dependencies")
    parser.add_argument("--node", default="node", help="Node executable")
    parser.add_argument("--source-cache", type=Path, help="Optional content-addressed source and archive cache")
    options = parser.parse_args()
    executable = shutil.which(options.node)
    if executable is None:
        parser.error("Node executable not found")
    options.node = str(Path(executable).absolute())
    options.adapter = options.adapter.resolve()
    with TemporaryDirectory(prefix="fixed-property-bound-") as directory:
        work = Path(directory).resolve()
        options.source_cache = (options.source_cache or work / "source-cache").resolve()
        options.source_cache.mkdir(parents=True, exist_ok=True)
        result = verify(options, work)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
