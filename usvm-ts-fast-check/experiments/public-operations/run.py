"""Acquire and replay the frozen public-class operation continuation experiment."""
import argparse
import gzip
import hashlib
import io
import json
import random
import re
import shutil
import subprocess
import sys
import time
import tarfile
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPTS = HERE.parents[1] / "scripts"
sys.path.insert(0, str(SCRIPTS))
from pbt_experiment import replay_inputs, verify_sources
from crossed_replay import crossed_inputs

ORIGINAL_MODES = {"pbt": "PBT_ONLY", "sequential": "SEQUENTIAL", "guided": "COVERAGE_FEEDBACK"}
OUTCOMES = {"holds": "HOLDS", "false": "FALSE", "threw": "THREW"}
STATEMENT_FIELDS = ("memberName", "kind", "startOffset", "endOffset", "startLine", "startColumn", "endLine", "endColumn")


def load(path):
    return json.loads(path.read_text())


def save(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def checked(data, digest, description):
    if sha(data) != digest:
        raise ValueError(f"Source identity mismatch for {description}")
    return data


def acquire(url, cache, digest):
    target = cache / digest
    if not target.exists():
        with urllib.request.urlopen(url, timeout=45) as response:
            data = checked(response.read(), digest, url)
        target.write_bytes(data)
    return checked(target.read_bytes(), digest, url)


def original_sources(specimen, folder, cache):
    for relative, digest in specimen["sourceSha256"].items():
        destination = folder / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        remote = specimen["remoteSources"].get(relative)
        if remote is None:
            data = (HERE / "fixtures" / specimen["id"] / relative).read_bytes()
        elif "archive" in remote:
            archive_data = acquire(remote["archive"], cache, remote["archiveSha256"])
            with tarfile.open(fileobj=io.BytesIO(archive_data), mode="r:gz") as archive:
                member = archive.extractfile(remote["member"])
                if member is None:
                    raise ValueError(f"No archive member {remote['member']}")
                with member:
                    data = member.read()
        else:
            data = acquire(remote["url"], cache, digest)
        destination.write_bytes(checked(data, digest, relative))

    case = {key: value for key, value in specimen.items()
            if key not in {"remoteSources", "contracts", "contractSha256"}}
    case["sourceRoot"] = str(folder)
    verify_sources(case)
    return case


def prepare(case, recipe):
    class_source = case["classSource"]
    source_hash = case["sourceSha256"][class_source]
    raw = checked((Path(case["sourceRoot"]) / class_source).read_bytes(), source_hash, class_source).decode()
    statements = []
    for row in recipe["statements"]:
        position = dict(zip(STATEMENT_FIELDS, row))
        identity = f"{source_hash}:{position['startOffset']}:{position['endOffset']}:{position['kind']}"
        statements.append(dict(id=identity, **position))

    edits = recipe["edits"]
    counter = recipe["counterGlobalName"]

    def expand(token):
        if token[0] == "@COUNTER@":
            return counter
        return statements[int(token[1])]["id"]

    for start, end, insertion in reversed(edits):
        replacement = re.sub(r"@COUNTER@|@ID(\d+)@", expand, insertion)
        raw = raw[:start] + replacement + raw[end:]
    checked(raw.encode(), recipe["instrumentedSha256"], f"counted {class_source}")
    universe = {"sourceFile": class_source, "className": case["className"], "sourceSha256": source_hash,
                "instrumenterVersion": recipe["instrumenterVersion"], "statements": statements}
    record = json.dumps(universe, separators=(",", ":"), ensure_ascii=False).encode()
    checked(record, recipe["universeSha256"], f"AST universe {class_source}")
    universe["sha256"] = recipe["universeSha256"]
    return {
        "supported": True, "sourceSha256": dict(case["sourceSha256"]), "universe": universe,
        "instrumentedSource": raw, "instrumentedSha256": recipe["instrumentedSha256"],
        "counterGlobalName": counter, "excludedExecutionScopes": recipe["excludedExecutionScopes"],
        "verificationBoundary": "SCENARIO_OBSERVATIONS" if case.get("diagnosticScenario") else "ORACLE_ONLY",
    }


def archive(path):
    if path.exists() and path.stat().st_size:
        zipped = path.with_name(f"{path.name}.gz")
        with path.open("rb") as source, gzip.open(zipped, "wb", compresslevel=3) as destination:
            shutil.copyfileobj(source, destination)
        path.unlink()


def run_process(command, folder, name, timeout, *, cwd=None, compress=False):
    started = time.monotonic()
    stdout_path = folder / f"{name}.stdout"
    stderr_path = folder / f"{name}.stderr"
    with stdout_path.open("wb") as stdout, stderr_path.open("wb") as stderr:
        try:
            completed = subprocess.run(command, cwd=cwd or folder, timeout=timeout, stdout=stdout, stderr=stderr)
            result = {"exitCode": completed.returncode}
        except subprocess.TimeoutExpired:
            result = {"timeoutSeconds": timeout}

    result["elapsedMillis"] = round(1000 * (time.monotonic() - started))
    if compress:
        archive(stdout_path)
        archive(stderr_path)
    return result


def replay(options, case, prepared, batch, folder):
    records = batch["inputs"]
    credited = set()
    verified_count = 0
    verified_violations = 0
    failed = 0
    for start in range(0, len(records), 1024):
        chunk = records[start:start + 1024]
        receipt = f"replay-{batch['id']}-{start}"
        request = folder / f"{receipt}-request.json"
        output = folder / f"{receipt}-response.json"
        save(request, dict(case, prepared=prepared, inputs=chunk, isolateInputs=batch.get("isolateInputs", False)))
        process = run_process([options.node, SCRIPTS / "class-coverage-replay.mjs", "replay", options.adapter,
                               request, output], folder, receipt, 60, compress=options.compress)
        received = load(output)["records"] if process.get("exitCode") == 0 and output.exists() else []
        if options.compress:
            archive(request)
            archive(output)
        if len(received) != len(chunk):
            failed += len(chunk)
            continue
        for offered, row in zip(chunk, received):
            if row["verified"]:
                verified_count += 1
                verified_violations += offered["outcome"] in ("FALSE", "THREW")
                credited.update(row["creditedStatementIds"])
            else:
                failed += 1
    return {"ids": sorted(credited), "verified": verified_count, "offered": len(records),
            "failed": failed, "verifiedViolations": verified_violations}


def captured_pbt(concrete, expected_sources):
    capture = concrete.get("inputExport")
    if capture is None:
        return [], 1
    sources = {source["module"]: source["sha256"] for source in capture.get("verifiedSources", [])}
    if sources != expected_sources:
        raise ValueError("The campaign capture does not match the frozen sources")

    missing = capture["droppedInvocations"] + capture["pendingInvocations"]
    unsupported_records = 0
    inputs = []
    for record in capture["records"]:
        if record["input"].get("status") != "captured":
            unsupported_records += 1
            continue
        if record["admission"] == "rejected":
            continue
        value = record["input"].get("value", {})
        outcome = OUTCOMES.get(record["outcome"])
        if (record["admission"] != "admitted" or record["phase"] not in ("generation", "explicit", "shrink", "replay")
                or value.get("kind") != "array" or outcome is None):
            missing += 1
            continue
        inputs.append({"inputs": value["elements"], "admission": "ADMITTED", "outcome": outcome})
    missing += max(capture["unsupportedInputs"], unsupported_records)
    return inputs, missing


def terminal_replay_inputs(artifact):
    # The shared Python driver can also replay crossed goals. Give it the terminal
    # view so the portable panel can count those goals in its own batch once.
    terminal_result = dict(artifact["result"])
    terminal_result.pop("symbolicGoalReplays", None)
    symbolic = terminal_result.get("symbolic")
    trace = symbolic.get("edgeGuidance") if symbolic else None
    if trace:
        terminal_trace = dict(trace, replays=[row for row in trace.get("replays", [])
                                              if not row.get("crossedBeforeCompletion")])
        terminal_result["symbolic"] = dict(symbolic, edgeGuidance=terminal_trace)
    return replay_inputs(dict(artifact, result=terminal_result))


def campaign(options, case, prepared, folder, mode, seed, budget, *, replay_symbolic=True):
    folder.mkdir()
    request = folder / "request.json"
    output = folder / "campaign.json"
    configuration = {"seed": seed, "numRuns": 1_000_000, "timeoutMillis": budget,
                     "inputSampling": "related-numbers", "coverageRequest": {"admittedOnly": True},
                     "inputExportRequest": {"sources": [{"module": key, "sha256": value}
                                                        for key, value in case["sourceSha256"].items()],
                                            "maxInvocations": 100_000, "maxArrayElements": 64, "maxBytes": 67_108_864}}
    command = {"sourceRoot": case["sourceRoot"], "property": case["property"], "mode": mode,
               "configuration": configuration, "validationReserveMillis": 4_000, "publicationReserveMillis": 2_000,
               "completedInputLimit": 0 if mode == "PBT_ONLY" else 256,
               "nodeExecutable": options.node, "shrinkWitness": False}
    if mode in ("SEQUENTIAL", "COVERAGE_FEEDBACK"):
        command["pbtAllocationMillis"] = 5_000
    if mode == "COVERAGE_FEEDBACK":
        command["statementCoverageFeedback"] = True
    save(request, command)

    library = options.distribution / "lib"
    launcher = [options.java, f"-Dorg.usvm.ts.pbt.fastcheck.runtime={options.adapter}",
                "-cp", str(library / "*"), "org.usvm.ts.pbt.cli.FastCheckCliKt"]
    process = run_process([*launcher, "campaign-file", request, output], folder, "campaign",
                          budget / 1000 + 10, cwd=options.distribution, compress=options.compress)
    cell = {"process": process, "mode": mode, "universeSha256": prepared["universe"]["sha256"], "batches": {}}
    if not output.exists():
        cell["status"] = "NO_CAMPAIGN"
        save(folder / "cell.json", cell)
        return cell

    artifact = load(output)
    if options.compress:
        archive(output)
    result = artifact["result"]
    concrete_failure = (result.get("concrete") or {}).get("failure") or {}
    cell.update(status="ARTIFACT", stop=result.get("stop"), campaignElapsedMillis=result.get("elapsedMillis"),
                diagnostic=result.get("diagnostic"), concreteViolation=concrete_failure.get("kind") == "property",
                symbolicStatus=(result.get("symbolic") or {}).get("status"),
                symbolicDiagnostics=(result.get("symbolic") or {}).get("diagnostics", []))
    if mode != "SYMBOLIC_ONLY":
        inputs, missing = captured_pbt(result.get("concrete") or {}, case["sourceSha256"])
        pbt = replay(options, case, prepared, {"id": "pbt", "inputs": inputs}, folder)
        pbt["omitted"] = missing
        cell["batches"]["pbt"] = pbt
    if mode != "PBT_ONLY" and replay_symbolic:
        batches, omissions = terminal_replay_inputs(artifact)
        symbolic = next((batch for batch in batches if batch["id"] == "symbolic"), None)
        if symbolic is not None:
            verified = replay(options, case, prepared, symbolic, folder)
            verified["omitted"] = sum(value for key, value in omissions.items() if key.startswith("symbolic"))
            cell["batches"]["symbolic"] = verified
            crossings, counts = crossed_inputs(result, case, symbolic["inputs"])
            cell["crossings"] = counts
            if counts["confirmed"] or counts["receipts"]:
                batch = {"id": "crossed", "inputs": crossings, "isolateInputs": True}
                verified = replay(options, case, prepared, batch, folder)
                verified["omitted"] = counts["omitted"]
                cell["batches"]["crossed"] = verified
    save(folder / "cell.json", cell)
    return cell


def complete(batch):
    return bool(batch) and batch["verified"] == batch["offered"] and not batch["failed"] and not batch["omitted"]


def complete_pbt(batch):
    return complete(batch) and batch["verified"] > 0


def complete_symbolic(batch, status):
    if not complete(batch):
        return False
    if status in ("NO_VIOLATION_REACHED", "PRECONDITION_REJECTED"):
        return True
    return status in ("VIOLATION_REACHED", "TIMEOUT") and batch["verified"] > 0


def measurement_status(baseline, shared, continuations=None):
    if not complete_pbt(shared):
        return "PREFIX_INCOMPLETE"
    if not complete_pbt(baseline):
        return "INCOMPLETE"
    if continuations is None:
        return "NO_UNVISITED_CONTRACT"

    pbt = continuations.get("pbt") or {}
    usvm = continuations.get("usvm") or {}
    both_complete = complete_pbt(pbt.get("batch")) and complete_symbolic(usvm.get("batch"), usvm.get("symbolicStatus"))
    return "MEASURED" if both_complete else "INCOMPLETE"


def select_operations(specimen, universe, hits):
    return [name for name in sorted(specimen["contracts"])
            if any(statement["memberName"] == name for statement in universe["statements"])
            and not any(statement["memberName"] == name and statement["id"] in hits
                        for statement in universe["statements"])]


def install_contract(specimen, case, selected):
    catalog = specimen["contracts"]
    names = {name for method in selected for name in catalog[method]}
    inputs = [entry for entry in case["property"]["inputs"] if entry["name"] in names]
    if names != {entry["name"] for entry in inputs}:
        raise ValueError("The selected operations require undeclared inputs")

    filename = "MemberContract.ts"
    root = checked((HERE / "fixtures" / case["id"] / filename).read_bytes(),
                   specimen["contractSha256"], filename).decode().rstrip()
    type_name = lambda entry: "number[]" if entry["domain"]["kind"] == "array" else "number"
    args = ", ".join(f"{entry['name']}: {type_name(entry)}" for entry in inputs)
    calls = [f"    const holds{index} = {method}({', '.join(catalog[method])});"
             for index, method in enumerate(selected)]
    checks = " && ".join(f"holds{index}" for index in range(len(selected)))
    contract = "\n".join([root, "", f"export function check({args}): boolean {{", *calls, "",
                          f"    return {checks};", "}", ""]).encode()
    (Path(case["sourceRoot"]) / filename).write_bytes(contract)
    expanded = dict(case, sourceSha256=dict(case["sourceSha256"], **{filename: sha(contract)}),
                    property={"id": case["property"]["id"] + ".operations", "inputs": inputs,
                              "predicate": {"module": filename, "exportName": "check"}})
    expanded.pop("diagnosticScenario", None)
    verify_sources(expanded)
    return expanded


def measure(options, specimen, recipe, seeds):
    folder = options.output / specimen["id"]
    folder.mkdir()
    cache = options.output / "source-cache"
    cache.mkdir(exist_ok=True)
    case = original_sources(specimen, folder / "source", cache)
    original = prepare(case, recipe)
    sequence = [("baseline", "PBT_ONLY"), ("prefix", "COVERAGE_FEEDBACK")]
    random.Random(f"{specimen['id']}/{seeds['original']}").shuffle(sequence)
    initial = {arm: campaign(options, case, original, folder / arm, mode, seeds["original"], 24_000,
                             replay_symbolic=False)
               for arm, mode in sequence}
    baseline = initial["baseline"]["batches"].get("pbt")
    shared = initial["prefix"]["batches"].get("pbt")
    summary = {"statements": len(original["universe"]["statements"]), "baseline": baseline, "sharedPrefix": shared}
    if not complete_pbt(shared):
        return dict(summary, status="PREFIX_INCOMPLETE")
    hits = set(shared["ids"])
    selected = select_operations(specimen, original["universe"], hits)
    summary["selected"] = selected
    save(folder / "selection.json", {"selected": selected, "prefixIds": sorted(hits)})
    if not selected:
        return dict(summary, status=measurement_status(baseline, shared))

    expanded = install_contract(specimen, case, selected)
    counted = prepare(expanded, recipe)
    if counted["universe"] != original["universe"]:
        raise ValueError("The expanded contract changed the original AST universe")
    arms = [("pbt", "PBT_ONLY", "pbt"), ("usvm", "SYMBOLIC_ONLY", "symbolic")]
    random.Random(f"{specimen['id']}/{seeds['continuation']}").shuffle(arms)
    summary["continuations"] = {}
    full_baseline = set(baseline["ids"]) if complete_pbt(baseline) else None
    for label, mode, batch_id in arms:
        cell = campaign(options, expanded, counted, folder / label, mode, seeds["continuation"], 19_000)
        batch = cell["batches"].get(batch_id)
        combined = hits | set(batch["ids"]) if batch is not None else None
        added = sorted(combined - full_baseline) if full_baseline is not None and combined is not None else None
        phase_complete = complete_pbt(batch) if label == "pbt" else complete_symbolic(batch, cell.get("symbolicStatus"))
        difference = (100 * (len(combined) - len(full_baseline)) / summary["statements"]
                      if full_baseline is not None and combined is not None and phase_complete else None)
        summary["continuations"][label] = {"status": cell["status"], "stop": cell.get("stop"),
                                            "symbolicStatus": cell.get("symbolicStatus"), "batch": batch,
                                            "union": sorted(combined) if combined is not None else None,
                                            "newAgainstOriginalPbt": added, "deltaAgainstOriginalPbtPp": difference}
    pbt = summary["continuations"]["pbt"]
    usvm = summary["continuations"]["usvm"]
    if complete_pbt(pbt["batch"]) and complete_symbolic(usvm["batch"], usvm["symbolicStatus"]):
        summary["usvmAgainstExpandedPbtPp"] = 100 * (len(usvm["union"]) - len(pbt["union"])) / summary["statements"]
    return dict(summary, status=measurement_status(baseline, shared, summary["continuations"]))



def complete_symbolic_evidence(batches, status):
    completed = batches.get("symbolic")
    crossed = batches.get("crossed")
    if crossed is None:
        return complete_symbolic(completed, status)
    if not (complete(completed) and complete(crossed)):
        return False

    verified = sum(batch["verified"] for batch in (completed, crossed))
    return complete_symbolic(dict(completed, offered=verified, verified=verified), status)


def original_cell(cell):
    observed = cell["batches"]
    confirmed = set().union(*(set(batch["ids"]) for batch in observed.values()))
    status = cell.get("symbolicStatus")
    pbt = observed.get("pbt") or {}
    pbt_fault = cell.get("concreteViolation") and status is None and pbt.get("verifiedViolations", 0) > 0
    no_continuation_needed = cell["mode"] == "PBT_ONLY" or pbt_fault
    full = cell["status"] == "ARTIFACT" and complete_pbt(observed.get("pbt")) and (
        no_continuation_needed or complete_symbolic_evidence(observed, status)
    )
    return {"status": cell["status"], "stop": cell.get("stop"), "symbolicStatus": cell.get("symbolicStatus"),
            "replayComplete": full, "coveredCount": len(confirmed), "coveredIds": sorted(confirmed),
            "batches": observed, "process": cell["process"], "crossings": cell.get("crossings"),
            "campaignElapsedMillis": cell.get("campaignElapsedMillis"), "diagnostic": cell.get("diagnostic"),
            "symbolicDiagnostics": cell.get("symbolicDiagnostics", [])}


def run_original_panel(options, manifest, recipes, cases):
    order = load(HERE / "original-order.json")
    ordered = [(job["case"], job["arm"]) for job in order]
    expected = {(slug, arm) for slug in manifest["cases"] for arm in ORIGINAL_MODES}
    if len(ordered) != len(expected) or set(ordered) != expected:
        raise ValueError("The original schedule must contain each case and mode exactly once")

    seed = manifest["seeds"]["original"]
    cache = options.output / "source-cache"
    cache.mkdir()
    state = {}
    results = {}
    for slug, arm in ordered:
        if slug not in cases:
            continue
        folder = options.output / slug
        if slug not in state:
            folder.mkdir()
            try:
                case = original_sources(manifest["cases"][slug], folder / "source", cache)
                counted = prepare(case, recipes[slug])
            except (OSError, ValueError, KeyError) as error:
                results[slug] = {"status": "HARNESS_ERROR", "diagnostic": str(error), "arms": {}}
                state[slug] = None
            else:
                results[slug] = {"status": "MEASURED", "statements": len(counted["universe"]["statements"]), "arms": {}}
                state[slug] = case, counted
        if state[slug] is None:
            continue

        case, counted = state[slug]
        try:
            cell = campaign(options, case, counted, folder / arm, ORIGINAL_MODES[arm], seed, 24_000)
            results[slug]["arms"][arm] = original_cell(cell)
        except (OSError, ValueError, KeyError) as error:
            results[slug]["arms"][arm] = {"status": "HARNESS_ERROR", "diagnostic": str(error), "replayComplete": False}
        print(slug, arm, results[slug]["arms"][arm]["status"], flush=True)

    compared = {"sequential": [], "guided": []}
    for result in results.values():
        arms = result["arms"]
        if result["status"] == "MEASURED" and not all(
            arms.get(arm, {}).get("replayComplete") for arm in ORIGINAL_MODES
        ):
            result["status"] = "INCOMPLETE"
        baseline = arms.get("pbt") or {}
        for arm, deltas in compared.items():
            experiment = arms.get(arm) or {}
            if baseline.get("replayComplete") and experiment.get("replayComplete"):
                delta = 100 * (experiment["coveredCount"] - baseline["coveredCount"]) / result["statements"]
                experiment["deltaAgainstOriginalPbtPp"] = delta
                deltas.append(delta)
    save(options.output / "summary.json", {
        "seed": seed, "subjects": results,
        "fullyReplayedPairs": {arm: len(values) for arm, values in compared.items()},
        "macroDeltaPp": {arm: sum(values) / len(values) if values else None for arm, values in compared.items()},
    })
    return results

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--distribution", required=True, type=Path, help="Compatible installed campaign CLI")
    parser.add_argument("--output", required=True, type=Path, help="New output directory")
    parser.add_argument("--node", default="node")
    parser.add_argument("--java", default="java")
    parser.add_argument("--adapter", type=Path, help="Override the distribution's bundled FastCheck adapter")
    parser.add_argument("--case", action="append", help="Optional subject slug, repeatable")
    parser.add_argument("--panel", choices=("operations", "original"), default="operations")
    parser.add_argument("--compress", action="store_true", help="Compress raw campaign and replay files after reading")
    options = parser.parse_args()
    options.distribution = options.distribution.resolve()
    options.adapter = (options.adapter or options.distribution / "lib/fast-check-adapter").resolve()
    if not options.java.startswith("/"):
        options.java = shutil.which(options.java) or parser.error("Java executable not found")
    if not options.node.startswith("/"):
        options.node = shutil.which(options.node) or parser.error("Node executable not found")
    options.output = options.output.resolve()
    options.output.mkdir(parents=True)
    manifest = load(HERE / "manifest.json")
    recipes = load(HERE / "class-recipes.json")
    cases = options.case or sorted(manifest["cases"])
    if not set(cases).issubset(manifest["cases"]):
        parser.error("Unknown case slug")
    if options.panel == "original":
        results = run_original_panel(options, manifest, recipes, cases)
        if any(row["status"] != "MEASURED" for row in results.values()):
            sys.exit(1)
        return

    results = {}
    for slug in cases:
        try:
            results[slug] = measure(options, manifest["cases"][slug], recipes[slug], manifest["seeds"])
        except (OSError, ValueError, KeyError) as error:
            results[slug] = {"status": "HARNESS_ERROR", "diagnostic": str(error)}
        save(options.output / "summary.json", results)
        print(slug, results[slug]["status"], flush=True)
    if any(result["status"] not in ("MEASURED", "NO_UNVISITED_CONTRACT") for result in results.values()):
        sys.exit(1)


if __name__ == "__main__":
    main()
