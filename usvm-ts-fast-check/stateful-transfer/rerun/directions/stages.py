"""Reuse the original programs, generators, replay checks and budgets on fresh runs."""
import sys

from run import CODE, HERE, JAZZER, check, command, configure_node, read, require


def finished(folder):
    plan = read(folder / "plan.json")
    finish = read(folder / "finish.json")
    check(folder / "plan.json", finish["plan"])
    jobs = [{key: row[key] for key in ("name", "seed", "arm")} for row in finish["logs"]]
    require(jobs == plan["jobs"], f"Different execution order in {folder}")
    for file, expected in plan.get("code", {}).items():
        check(CODE / file, expected)
    return plan


def prepare(out):
    # Require the new run marker before writing any analysis or starting further trials.
    marker = read(out / "rerun.json")
    require(marker["guidedDefault"] == "HINT", "Wrong selector")
    check(out / "runtime.json", marker["runtime"])
    plan = finished(out / "native")
    require(plan["runtime"] == read(out / "runtime.json"), "Runtime changed after collection")
    current = plan["runtime"]["engine"]
    reference = marker["referenceEngine"]
    changed = {file for file in current if current[file] != reference.get(file)}
    require(current.keys() == reference.keys() and changed == {"usvm-ts-pbt.jar"},
            "Only usvm-ts-pbt.jar may differ from the reference runtime")
    for file, expected in current.items():
        check(out / "engine" / file, expected)
    check(out / JAZZER, marker["jazzer"])
    configure_node(marker["node"])
    command("node", HERE / "measure.cjs", out, "--native", output=out / "initial.json")


def analyze(out):
    command("node", HERE / "measure.cjs", out, output=out / "measurements.json")
    command("node", CODE / "informed.cjs", out, output=out / "informed.json")
    command(sys.executable, "-B", CODE / "summarize.py", out, output=out / "summary.log")
    from report import report
    report(out)


def verify(out):
    for study, result in [("concrete", "verified.json"), ("partial", "partial-audit.json")]:
        command(sys.executable, "-B", CODE / "verify_inputs.py", out / study, output=out / result)
        checked = read(out / result)
        require(checked["ok"] and not checked["errors"], f"Failed input checks in {study}")
        jobs = finished(out / study)["jobs"]
        require(checked["checked"] == len(jobs), f"Missing input checks in {study}")
        for row, job in zip(checked["runs"], jobs):
            require(all(row[k] == v for k, v in job.items()), "Unexpected audit order")
            raw = read(out / study / row["name"] / str(row["seed"]) / row["arm"] / "result.json")
            for field in ("rows", "phases", "initial", "calls", "saturated"):
                require(raw[field] == row[field], f"Mismatch in {field} of {job}")
        print(study, checked["checked"], "runs,", checked["calls"], "inputs checked")


def run_stages(out, stage):
    prepare(out)
    if stage in ("concrete", "all"):
        command("node", CODE / "compare.cjs", out / "concrete")
    finished(out / "concrete")
    if stage in ("partial", "all"):
        command("node", CODE / "partial.cjs", out / "partial")
    if stage in ("analyze", "verify", "all"):
        finished(out / "partial")
        analyze(out)
    if stage in ("verify", "all"):
        verify(out)
