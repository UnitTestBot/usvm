"""Compare old and corrected statement telemetry on pinned natural properties."""
import argparse
import gzip
import hashlib
import json
import sys
from collections import defaultdict
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
BASELINE = HERE.parent / "startup-deadline-panel"


def load(path):
    return json.loads(path.read_text())


def dump(path, value):
    path.write_text(json.dumps(value, indent=2) + chr(10))


def artifact(path):
    with gzip.open(path, "rt") as stream:
        return json.load(stream)


def predict_coverage_by_member(case, prepared, campaign, cell):
    concrete = campaign["result"].get("concrete") or {}
    coverage = concrete.get("coverage") or {}
    class_file = str(Path(case["sourceRoot"]) / case["classSource"])
    coverage_file = next((file for file in coverage.get("files", []) if file["path"] == class_file), None)
    counters = coverage_file["statements"] if coverage_file is not None else []
    native_ids = set(cell.get("batches", {}).get("pbt", {}).get("ids", []))
    members = defaultdict(list)
    for statement in prepared["universe"]["statements"]:
        members[statement["memberName"]].append(statement)

    output = {}
    for member, statements in sorted(members.items()):
        first = min(stmt["startLine"] for stmt in statements)
        last = max(stmt["endLine"] for stmt in statements)
        lines = [row for row in counters if first <= row["location"]["start"]["line"] <= last]
        hits = sorted({row["location"]["start"]["line"] for row in lines if row["hits"] > 0})
        exact = [stmt["id"] for stmt in statements if stmt["id"] in native_ids]
        output[member] = {"adapterPositiveLines": hits,
                          "adapterReportedMaxHits": max((row["hits"] for row in lines), default=None),
                          "nativeExactStatementCount": len(exact), "nativeStatementIds": exact}
    return {"available": coverage_file is not None, "members": output,
            "diagnostics": coverage.get("diagnostics", []), "provenance": coverage.get("provenance")}


def execute(portable, options, specimen, recipe, scheduled, fixed, folder):
    slug = specimen["id"]
    source = BASELINE / "run" / slug / "source"
    case = {key: value for key, value in specimen.items() if key not in ("remoteSources", "contracts", "contractSha256")}
    case["sourceRoot"] = str(source)
    portable.verify_sources(case)
    prepared = portable.prepare(case, recipe)
    previous = portable.run_process

    def fixed_process(command, cell_directory, name, timeout, **controls):
        if name == "campaign":
            path = Path(command[-2])
            request = load(path)
            request["configuration"]["numRuns"] = len(scheduled)
            request["configuration"]["examples"] = scheduled
            dump(path, request)
        return previous(command, cell_directory, name, timeout, **controls)

    if scheduled is not None:
        portable.run_process = fixed_process
    try:
        cell = portable.campaign(options, case, prepared, folder, "COVERAGE_FEEDBACK", fixed["seed"],
                                 fixed["campaignBudgetMillis"])
    finally:
        portable.run_process = previous
    published = folder / "campaign.json.gz"
    if not published.exists():
        return {"status": "NO_CAMPAIGN", "process": cell.get("process")}

    recorded = artifact(published)
    result = recorded["result"]
    concrete = result.get("concrete") or {}
    captured, omissions = portable.captured_pbt(concrete, case["sourceSha256"])
    equal_inputs = (not omissions and [entry["inputs"] for entry in captured] == scheduled
                    if scheduled is not None else None)
    symbolic = result.get("symbolic") or {}
    trace = symbolic.get("edgeGuidance") or {}
    summary = portable.original_cell(cell)
    comparable = (equal_inputs and portable.complete_pbt(cell.get("batches", {}).get("pbt"))
                  if scheduled is not None else None)
    return {
        **summary, "allFixedInputsReproduced": comparable,
        "concreteInputs": len(captured), "universeSha256": prepared["universe"]["sha256"],
        "targetCoverage": predict_coverage_by_member(case, prepared, recorded, cell),
        "guidance": {key: trace.get(key) for key in
                     ("evidenceStatus", "initialGoals", "initialStatementGoals",
                      "attemptedGoals", "attemptedStatementGoals", "confirmedStatements", "diagnostics")},
    }


def run_all(args):
    sys.path.insert(0, str(args.driver))
    import run as portable

    fixed = load(HERE / "fixed-inputs.json")
    manifest = load(BASELINE / "manifest.json")
    recipes = load(args.driver / "class-recipes.json")
    output = args.output.resolve()
    output.mkdir(parents=True)
    results = {}
    jobs = fixed["schedule"] if args.phase == "fixed" else load(HERE / "panel-order.json")
    for slug, arm in jobs:
        folder = output / slug
        folder.mkdir(exist_ok=True)
        distribution = (args.old_distribution if arm == "old" else args.new_distribution).resolve()
        adapter = (args.old_adapter if arm == "old" else args.new_adapter).resolve()
        options = SimpleNamespace(distribution=distribution, java=args.java, node=args.node, compress=True, adapter=adapter)
        scheduled = fixed["cohort"][slug]["examples"] if args.phase == "fixed" else None
        try:
            result = execute(portable, options, manifest["cases"][slug], recipes[slug],
                             scheduled, fixed, folder / arm)
        except (KeyError, OSError, ValueError) as error:
            result = {"status": "HARNESS_ERROR", "diagnostic": str(error)}
        results.setdefault(slug, {})[arm] = result
        dump(output / "results.json", results)
        print(slug, arm, result["status"], result.get("allFixedInputsReproduced"), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("driver", "old-distribution", "new-distribution", "old-adapter", "new-adapter", "output"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    parser.add_argument("--phase", choices=("fixed", "panel"), required=True)
    parser.add_argument("--node", default="node")
    parser.add_argument("--java", default="java")
    run_all(parser.parse_args())


if __name__ == "__main__":
    main()
