#!/usr/bin/env python3
"""Run frozen four-mode PBT comparisons and regenerate tables from saved evidence."""

import argparse
import csv
import hashlib
import json
import math
import os
from pathlib import Path
import random
import signal
import subprocess
import time


MODES = ("PBT_ONLY", "SYMBOLIC_ONLY", "SEQUENTIAL", "COVERAGE_FEEDBACK")
STOP_CRITERION = "first original fault, PBT successful-run quota, symbolic exhaustion, or deadline"
SCRIPT_ROOT = Path(__file__).resolve().parent
PUBLICATION_RESERVE_MILLIS = 1000


def read_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def write_json(path, value):
    Path(path).write_text(json.dumps(value, ensure_ascii=True, indent=2) + "\n", encoding="utf-8")


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def run_process(command, directory, stem, timeout_seconds, *, deadline=None):
    """Retain failures and overruns; an absolute deadline also charges process creation."""
    started = time.monotonic()
    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
    wait_timeout = max(0.001, timeout_seconds) if deadline is None else max(0, deadline - time.monotonic())
    timed_out = False
    try:
        stdout, stderr = process.communicate(timeout=wait_timeout)
    except subprocess.TimeoutExpired:
        timed_out = True
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        stdout, stderr = process.communicate()
    completed = time.monotonic()
    if deadline is not None and completed >= deadline:
        timed_out = True
    (directory / f"{stem}.stdout").write_bytes(stdout)
    (directory / f"{stem}.stderr").write_bytes(stderr)
    return {"command": [str(part) for part in command], "exitCode": process.returncode,
            "timedOut": timed_out, "elapsedMillis": int((time.monotonic() - started) * 1000),
            "waitTimeoutMillis": int(wait_timeout * 1000)}


def verify_sources(case):
    root = Path(case["sourceRoot"])
    for relative, expected in case["sourceSha256"].items():
        selected = root / relative
        if Path(relative).is_absolute() or selected.resolve() != selected or root not in selected.parents:
            raise ValueError(f"Unsafe frozen source path: {relative}")
        if digest(selected) != expected:
            raise ValueError(f"Frozen source changed: {relative}")


def verify_runtime(frozen):
    for file, expected in frozen["runtimeSha256"].items():
        if digest(file) != expected:
            raise ValueError(f"Frozen experiment implementation changed: {file}")


def validate_manifest(manifest):
    if manifest["schemaVersion"] != 1 or not manifest["experimentId"]:
        raise ValueError("Experiment identity or schema version is invalid")
    seeds = manifest["seeds"]
    valid_seeds = seeds and len(set(seeds)) == len(seeds) and all(-(2 ** 31) <= seed < 2 ** 31 for seed in seeds)
    if not valid_seeds:
        raise ValueError("Independent seeds must be distinct signed 32-bit integers")
    budget = manifest["totalBudgetMillis"]
    replay_reserve = manifest["classReplayReserveMillis"]
    validation_reserve = manifest["validationReserveMillis"]
    valid_budget = 0 < replay_reserve < budget and 0 < validation_reserve < budget - replay_reserve \
        and 0 < manifest["pbtAllocationMillis"] < budget - replay_reserve - validation_reserve
    if not valid_budget:
        raise ValueError("PBT, runner validation and class replay allocations must fit the total budget")
    valid_limits = 0 < manifest["numRuns"] <= manifest["pbtInputLimit"] <= 64 \
        and manifest["symbolicInputLimit"] > 0 and 1 <= manifest["maxArrayElements"] <= 64 \
        and 1024 <= manifest["maxObservationBytes"] <= 65_536
    if not valid_limits:
        raise ValueError("Frozen limits must fit the adapter's 64-invocation/64-element/65536-byte capture contract")
    unique_cases = manifest["cases"] and len({case["id"] for case in manifest["cases"]}) == len(manifest["cases"])
    if not unique_cases:
        raise ValueError("The manifest must contain distinct case identities")
    for case in manifest["cases"]:
        safe_id = case["id"] and all(character.isalnum() or character in "-_" for character in case["id"])
        if not safe_id:
            raise ValueError("Case identities must be safe directory names")
        if case["population"] not in ("real", "artificial", "mutant", "correct-control"):
            raise ValueError("Case population must separate real, artificial, mutant and correct controls")
        has_provenance = all(case[key] for key in ("project", "revision", "license", "provenance", "sourceSha256"))
        if not has_provenance:
            raise ValueError("Every case must freeze source hashes, revision, license and provenance")


def freeze(manifest_path, output, distribution, adapter, node):
    manifest = read_json(manifest_path)
    validate_manifest(manifest)
    output.mkdir(parents=True, exist_ok=False)
    runtime_started = time.monotonic()
    runtime_files = sorted((distribution / "lib").glob("*.jar"))
    runtime_files += sorted(path for path in (distribution / "bin").rglob("*") if path.is_file())
    runtime_files += sorted(path for path in (adapter / "dist/src").rglob("*") if path.is_file())
    runtime_files += sorted(path for path in (adapter / "node_modules").rglob("*") if path.is_file())
    runtime_files += [adapter / "package-lock.json", SCRIPT_ROOT / "class-coverage-replay.mjs", Path(__file__).resolve()]
    runtime_hashes = {str(path): digest(path) for path in runtime_files}
    runtime_elapsed = int((time.monotonic() - runtime_started) * 1000)
    cases = []
    for original in manifest["cases"]:
        started = time.monotonic()
        case = dict(original, sourceRoot=str((manifest_path.parent / original["sourceRoot"]).resolve()))
        verify_sources(case)
        directory = output / case["id"]
        directory.mkdir()
        write_json(directory / "prepare-request.json", case)
        process = run_process(
            [node, SCRIPT_ROOT / "class-coverage-replay.mjs", "prepare", adapter,
             directory / "prepare-request.json", directory / "prepared.json"], directory, "prepare", 30,
        )
        prepared = read_json(directory / "prepared.json") if (directory / "prepared.json").exists() else {}
        native_supported = False
        smoke_inputs = case.get("smokeInputs", [])
        if prepared.get("supported") and smoke_inputs:
            smoke_request = dict(case, prepared=prepared, inputs=smoke_inputs)
            write_json(directory / "smoke-request.json", smoke_request)
            smoke_process = run_process(
                [node, SCRIPT_ROOT / "class-coverage-replay.mjs", "replay", adapter,
                 directory / "smoke-request.json", directory / "smoke.json"], directory, "smoke", 30,
            )
            smoke = read_json(directory / "smoke.json") if (directory / "smoke.json").exists() else {}
            native_supported = smoke_process["exitCode"] == 0 and not smoke_process["timedOut"] \
                and len(smoke.get("records", [])) == len(smoke_inputs) \
                and all(record["verified"] for record in smoke.get("records", []))
        frontend_process = run_process(
            [distribution / "bin/usvm-ts-fast-check", "campaign-preflight", directory / "prepare-request.json",
             directory / "frontend.json"], directory, "frontend", 35,
        )
        frontend = read_json(directory / "frontend.json") if (directory / "frontend.json").exists() else {}
        frontend_supported = frontend_process["exitCode"] == 0 and not frontend_process["timedOut"] \
            and frontend.get("supported", False)
        case["preparation"] = {"process": process, "supported": prepared.get("supported", False),
                               "nativeSupported": native_supported, "frontendSupported": frontend_supported,
                               "frontendProcess": frontend_process,
                               "elapsedMillis": int((time.monotonic() - started) * 1000) + runtime_elapsed}
        if "universe" in prepared:
            case["universeSha256"] = prepared["universe"]["sha256"]
            case["totalStatements"] = len(prepared["universe"]["statements"])
        cases.append(case)
    frozen = dict(manifest, cases=cases, runtimeSha256=runtime_hashes, nodeCommand=node,
                  distribution=str(distribution), adapter=str(adapter), stopCriterion=STOP_CRITERION)
    write_json(output / "frozen.json", frozen)
    return frozen


def admitted_goal_coverage(candidate, native):
    coverage = native.get("coverage") or {}
    identity = coverage.get("identity") or {}
    provenance = coverage.get("provenance") or {}
    roots = provenance.get("sourceRoots", [])
    sources = candidate.get("sources", [])
    manifest = candidate.get("manifestSha256")
    if len(roots) != 1 or not sources or not manifest:
        return False

    source_hashes = {str(Path(roots[0]) / source["module"]): source["sha256"] for source in sources}
    return native.get("admission") == "ADMITTED" and not native.get("diagnostic") \
        and coverage.get("propertyId") == candidate.get("propertyId") \
        and coverage.get("admittedInvocations") == 1 \
        and provenance.get("request", {}).get("admittedOnly") is True \
        and identity.get("manifestSha256") == manifest and identity.get("sourceSha256") == source_hashes


def crossed_goal_replays(result, completed_keys):
    input_key = lambda inputs: json.dumps(inputs, sort_keys=True)
    trace = (result.get("symbolic") or {}).get("edgeGuidance") or {}
    confirmed_keys = {
        input_key(item["inputs"])
        for item in trace.get("replays", [])
        if item.get("crossedBeforeCompletion") and item["status"] == "CONFIRMED"
    } - completed_keys
    replays = {}
    unchecked = set()
    for item in result.get("symbolicGoalReplays", []):
        candidate = item["candidate"]
        key = input_key(candidate["inputs"])
        native = item["replay"]
        eligible = key in confirmed_keys and key not in replays and not item.get("predictedOutcomes") \
            and candidate["provenance"] == "usvm:goal-crossing" and item["completedWithinDeadline"] \
            and native["outcome"] == "HOLDS" and admitted_goal_coverage(candidate, native)
        if eligible:
            replays[key] = item
        else:
            unchecked.add(key)
    return list(replays.values()), len(unchecked | (confirmed_keys - replays.keys()))


def replay_inputs(artifact):
    result = artifact["result"]
    concrete = result.get("concrete")
    omissions = {"pbtDroppedInvocations": 0, "pbtUnavailableInputs": 0, "symbolicOmittedInputs": 0,
                 "symbolicUncheckedInputs": 0}
    batches = []
    if concrete is not None:
        observation = concrete.get("observations")
        omissions["pbtDroppedInvocations"] = observation.get("droppedInvocations", 0) if observation else 1
        invocations = []
        for invocation in (observation or {}).get("invocations", []):
            if invocation["phase"] == "shrink":
                continue
            value = invocation["input"]
            eligible = invocation["phase"] in ("generation", "explicit") and value["status"] == "captured"
            if not eligible or value.get("value", {}).get("kind") != "array":
                omissions["pbtUnavailableInputs"] += 1
                continue
            admission = {"admitted": "ADMITTED", "rejected": "PRECONDITION_REJECTED"}.get(invocation["admission"])
            outcome = {"holds": "HOLDS", "false": "FALSE", "threw": "THREW", "skipped": "SKIPPED"}.get(invocation["outcome"])
            if admission is None or outcome is None:
                omissions["pbtUnavailableInputs"] += 1
                continue
            invocations.append({"inputs": value["value"]["elements"], "admission": admission, "outcome": outcome})
        batches.append({"id": "pbt", "inputs": invocations})
    symbolic = result.get("symbolic")
    if symbolic is not None:
        omissions["symbolicOmittedInputs"] = symbolic.get("omittedCompletedInputs", 0)
        replays = result.get("symbolicInputReplays", [])
        omissions["symbolicUncheckedInputs"] = len(symbolic.get("completedInputs", [])) - len(replays)
        invocations = []
        for replay in replays:
            native = replay["replay"]
            matches = replay.get("predictedOutcomes") == [native["outcome"]]
            eligible = replay["completedWithinDeadline"] and not native.get("diagnostic") and matches
            if not eligible:
                omissions["symbolicUncheckedInputs"] += 1
                continue
            invocations.append({"inputs": replay["candidate"]["inputs"],
                                "admission": native["admission"], "outcome": native["outcome"]})
        completed_keys = {json.dumps(item["inputs"], sort_keys=True) for item in symbolic.get("completedInputs", [])}
        goal_replays, unchecked = crossed_goal_replays(result, completed_keys)
        omissions["symbolicUncheckedInputs"] += unchecked
        invocations.extend({"inputs": item["candidate"]["inputs"], "admission": "ADMITTED", "outcome": "HOLDS"}
                           for item in goal_replays)
        batches.append({"id": "symbolic", "inputs": invocations, "isolateInputs": True})
    if concrete is None and result["mode"] != "SYMBOLIC_ONLY":
        omissions["pbtUnavailableInputs"] += 1
    return batches, omissions


def verify_campaign_identity(request, artifact):
    expected_property = dict(request["property"], assertions=request["property"].get("assertions", []))
    for key in ("predicate", "precondition"):
        entry = expected_property.get(key)
        if entry is not None:
            expected_property[key] = dict(entry, executionKind=entry.get("executionKind", "sync"))
    expected_configuration = {"examples": [], "exactReplay": False, **request["configuration"]}
    expected_configuration["coverageRequest"] = {
        "scopes": ["source_under_test"], "includePatterns": [], "excludePatterns": [],
        "includeUnexecutedSources": False, **request["configuration"]["coverageRequest"],
    }
    observation = expected_configuration.get("observationRequest")
    if observation is not None:
        expected_configuration["observationRequest"] = {"maxPointsPerInvocation": 8, **observation}
    same_request = artifact["property"] == expected_property and artifact["configuration"] == expected_configuration \
        and artifact["metadata"]["sourceRoot"] == request["sourceRoot"] and artifact["result"]["mode"] == request["mode"] \
        and artifact["metadata"]["requestedNodeCommand"] == request["nodeExecutable"]
    same_controls = all(artifact.get(key) == request.get(key) for key in (
        "validationReserveMillis", "pbtAllocationMillis", "completedInputLimit", "shrinkWitness",
    ))
    if not same_request or not same_controls:
        raise ValueError("Campaign artifact does not match the requested property, source or controls")

    result = artifact["result"]
    property_id = request["property"]["id"]
    if result["propertyId"] != property_id:
        raise ValueError("Campaign result belongs to another property")
    capture_request = request["configuration"].get("inputExportRequest") or observation
    expected_sources = {source["module"]: source["sha256"] for source in capture_request["sources"]}
    for part in (result.get("concrete"), result.get("symbolic")):
        if part is not None and part["propertyId"] != property_id:
            raise ValueError("Campaign phase belongs to another property")
    concrete = result.get("concrete")
    if concrete is not None:
        capture = concrete.get("inputExport") or concrete.get("observations") or {}
        captured_sources = {source["module"]: source["sha256"] for source in capture.get("verifiedSources", [])}
        if concrete["seed"] != request["configuration"]["seed"] or captured_sources != expected_sources:
            raise ValueError("Captured PBT inputs do not match the requested seed and sources")
    replays = result.get("symbolicInputReplays", []) + result.get("symbolicGoalReplays", [])
    for replay in replays:
        candidate = replay["candidate"]
        sources = {source["module"]: source["sha256"] for source in candidate["sources"]}
        if candidate["propertyId"] != property_id or sources != expected_sources:
            raise ValueError("Native symbolic input belongs to another property or source snapshot")


def expected_budget_stop(result):
    concrete = result.get("concrete")
    failure_kind = ((concrete or {}).get("failure") or {}).get("kind")
    concrete_timeout = concrete is not None and concrete.get("status") == "failure" and failure_kind == "timeout"
    concrete_success = concrete is not None and concrete.get("status") == "success" and failure_kind is None
    mode = result["mode"]
    symbolic = result.get("symbolic")
    if result.get("confirmation") is not None:
        return False
    if mode == "PBT_ONLY":
        return concrete_timeout and symbolic is None and result["stop"] == "DEADLINE" and result.get("stoppedAt") == "PBT"
    if mode == "SYMBOLIC_ONLY":
        if concrete is not None:
            return False
    elif mode not in ("SEQUENTIAL", "COVERAGE_FEEDBACK") or not (concrete_timeout or concrete_success):
        return False
    if symbolic is None or symbolic.get("diagnostics") or symbolic.get("target") is not None:
        return False
    if symbolic["status"] == "TIMEOUT":
        return result["stop"] == "DEADLINE" and result.get("stoppedAt") in ("SYMBOLIC", "CONFIRMATION")
    return concrete_timeout and result["stop"] == "COMPLETED" and symbolic["status"] == "NO_VIOLATION_REACHED"


def budget_prefix_complete(artifact, omissions):
    if any(omissions.values()):
        return False
    if not expected_budget_stop(artifact["result"]):
        return False
    result = artifact["result"]
    concrete = result.get("concrete") or {}
    capture = concrete.get("inputExport") or concrete.get("observations") or {}
    if capture.get("pendingInvocations", 0) or capture.get("unsupportedInputs", 0):
        return False
    symbolic = result.get("symbolic") or {}
    input_key = lambda inputs: json.dumps(inputs, sort_keys=True)
    expected_outcomes = {}
    for item in symbolic.get("completedInputs", []):
        expected_outcomes.setdefault(input_key(item["inputs"]), set()).add(item["expectedOutcome"])
    replays = result.get("symbolicInputReplays", [])
    replayed = {input_key(item["candidate"]["inputs"]) for item in replays}
    if set(expected_outcomes) != replayed:
        return False
    _, unchecked_goals = crossed_goal_replays(result, set(expected_outcomes))
    if unchecked_goals:
        return False
    for replay in replays:
        predictions = set(replay.get("predictedOutcomes", []))
        input_predictions = expected_outcomes[input_key(replay["candidate"]["inputs"])]
        verified = predictions == input_predictions == {"HOLDS"} and replay["completedWithinDeadline"] is True \
            and replay["replay"]["admission"] == "ADMITTED" and replay["replay"]["outcome"] == "HOLDS" \
            and not replay["replay"].get("diagnostic")
        if not verified:
            return False
    return True


def run_cell(frozen, case, seed, mode, output):
    directory = output / case["id"] / str(seed) / mode
    directory.mkdir(parents=True)
    started = time.monotonic()
    preparation_cost = case["preparation"]["elapsedMillis"]
    remaining_budget = max(0, frozen["totalBudgetMillis"] - preparation_cost)
    deadline = started + remaining_budget / 1000
    runner_budget = remaining_budget - frozen["classReplayReserveMillis"]
    runner_deadline = deadline - frozen["classReplayReserveMillis"] / 1000
    wall_now = time.time()
    monotonic_now = time.monotonic()
    runner_deadline_epoch_millis = math.floor((wall_now + runner_deadline - monotonic_now) * 1000)
    summary = {"caseId": case["id"], "project": case["project"], "population": case["population"],
               "seed": seed, "mode": mode, "stopCriterion": STOP_CRITERION, "preparationChargedMillis": preparation_cost,
               "declaredTotalBudgetMillis": frozen["totalBudgetMillis"], "pbtRunQuota": frozen["numRuns"],
               "runnerDeadlineEpochMillis": runner_deadline_epoch_millis,
               "classReplayReserveMillis": frozen["classReplayReserveMillis"],
               "publicationReserveMillis": PUBLICATION_RESERVE_MILLIS,
               "totalStatements": case.get("totalStatements"), "universeSha256": case.get("universeSha256"),
               "coveredStatementIds": [], "coverageComplete": False, "confirmedViolation": False}
    try:
        verify_sources(case)
        verify_runtime(frozen)
        required_runner_reserves = frozen["validationReserveMillis"] + frozen["pbtAllocationMillis"] \
            + PUBLICATION_RESERVE_MILLIS
        if runner_budget <= required_runner_reserves:
            raise ValueError("Preparation exhausted the fixed campaign allocation")
        sources = [{"module": relative, "sha256": sha} for relative, sha in case["sourceSha256"].items()]
        configuration = {"seed": seed, "numRuns": frozen["numRuns"], "timeoutMillis": runner_budget,
                         "coverageRequest": {"admittedOnly": True},
                         "observationRequest": {"points": [], "sources": sources,
                                                "maxInvocations": frozen["pbtInputLimit"],
                                                "maxArrayElements": frozen["maxArrayElements"],
                                                "maxBytes": frozen["maxObservationBytes"]}}
        request = {"sourceRoot": case["sourceRoot"], "property": case["property"], "mode": mode,
                   "configuration": configuration, "validationReserveMillis": frozen["validationReserveMillis"],
                   "completedInputLimit": 0 if mode == "PBT_ONLY" else frozen["symbolicInputLimit"],
                   "nodeExecutable": frozen["nodeCommand"], "shrinkWitness": False,
                   "externalDeadlineEpochMillis": runner_deadline_epoch_millis,
                   "publicationReserveMillis": PUBLICATION_RESERVE_MILLIS}
        if mode in ("SEQUENTIAL", "COVERAGE_FEEDBACK"):
            request["pbtAllocationMillis"] = frozen["pbtAllocationMillis"]
        write_json(directory / "request.json", request)
        summary["runnerProcess"] = run_process(
            [Path(frozen["distribution"]) / "bin/usvm-ts-fast-check", "campaign-file",
             directory / "request.json", directory / "campaign.json"], directory, "runner",
            timeout_seconds=runner_budget / 1000, deadline=runner_deadline,
        )
        runner_process = summary["runnerProcess"]
        runner_timely = time.monotonic() < runner_deadline and not runner_process["timedOut"]
        runner_process["creditedWithinDeadline"] = False
        if not (directory / "campaign.json").exists():
            raise ValueError("Runner produced no completed artifact; raw process output is retained")
        artifact = read_json(directory / "campaign.json")
        result = artifact["result"]
        confirmation = result.get("confirmation") or {}
        failure = (result.get("concrete") or {}).get("failure") or {}
        summary["confirmedViolation"] = failure.get("kind") == "property" or confirmation.get("status") == "CONFIRMED_PROPERTY_VIOLATION"
        summary["campaignStop"] = result["stop"]
        summary["symbolicStatus"] = (result.get("symbolic") or {}).get("status")
        summary["symbolicDiagnostics"] = (result.get("symbolic") or {}).get("diagnostics", [])
        summary["campaignDiagnostic"] = result.get("diagnostic")
        summary["concreteFailureKind"] = failure.get("kind")
        concrete = result.get("concrete") or {}
        summary["pbtRuns"] = concrete.get("numRuns")
        summary["pbtSkips"] = concrete.get("numSkips")
        summary["pbtQuotaReached"] = concrete.get("status") == "success" and concrete.get("numRuns") == frozen["numRuns"]
        symbolic_supported = summary["symbolicStatus"] in (
            "VIOLATION_REACHED", "NO_VIOLATION_REACHED", "PRECONDITION_REJECTED", "TIMEOUT",
        )
        stopped_on_pbt_fault = result.get("symbolic") is None and failure.get("kind") == "property"
        summary["analysisSupported"] = (mode == "PBT_ONLY" or symbolic_supported or stopped_on_pbt_fault) \
            and not summary["symbolicDiagnostics"]
        batches, omissions = replay_inputs(artifact)
        summary["omissions"] = omissions
        verify_campaign_identity(request, artifact)
        runner_completed = runner_process["exitCode"] == 0 \
            or (runner_process["exitCode"] == 1 and summary["confirmedViolation"]) \
            or (runner_process["exitCode"] == 2 and budget_prefix_complete(artifact, omissions))
        runner_process["creditedWithinDeadline"] = runner_timely and runner_completed
        if summary["confirmedViolation"]:
            summary["findingReturnedByMillis"] = int((time.monotonic() - started) * 1000) + preparation_cost
            summary["confirmedViolationWithinBudget"] = summary["findingReturnedByMillis"] <= frozen["totalBudgetMillis"] \
                and runner_process["creditedWithinDeadline"]
        if not runner_process["creditedWithinDeadline"]:
            raise ValueError("Runner did not complete successfully within its deadline; raw artifact and output are retained")
        prepared = read_json(output / case["id"] / "prepared.json")
        if not prepared.get("supported"):
            raise ValueError("Frozen class universe/preflight is unsupported")
        summary["verificationBoundary"] = prepared["verificationBoundary"]
        covered = set()
        verified = True
        replay_processes = []
        for batch in batches:
            if time.monotonic() >= deadline:
                verified = False
                break
            replay_request = dict(case, prepared=prepared, inputs=batch["inputs"],
                                  isolateInputs=batch.get("isolateInputs", False))
            stem = batch["id"]
            write_json(directory / f"{stem}.request.json", replay_request)
            process = run_process(
                [frozen["nodeCommand"], SCRIPT_ROOT / "class-coverage-replay.mjs", "replay", frozen["adapter"],
                 directory / f"{stem}.request.json", directory / f"{stem}.replay.json"],
                directory, stem, timeout_seconds=remaining_budget / 1000, deadline=deadline,
            )
            timely = time.monotonic() < deadline and not process["timedOut"] and process["exitCode"] == 0
            process["batchId"] = stem
            process["creditedWithinDeadline"] = timely
            replay_processes.append(process)
            if not timely:
                verified = False
                break
            receipts = read_json(directory / f"{stem}.replay.json")["records"]
            verified = verified and len(receipts) == len(batch["inputs"]) and all(record["verified"] for record in receipts)
            for receipt in receipts:
                covered.update(receipt["creditedStatementIds"])
        summary["replayProcesses"] = replay_processes
        summary["coveredStatementIds"] = sorted(covered)
        summary["coverageComplete"] = verified and not any(omissions.values()) and not summary["runnerProcess"]["timedOut"]
        preflight_supported = case["preparation"]["nativeSupported"] and case["preparation"]["frontendSupported"]
        summary["preflightSupported"] = preflight_supported
        summary["primaryEligible"] = summary["coverageComplete"] and summary["analysisSupported"] \
            and preflight_supported and prepared["verificationBoundary"] == "SCENARIO_OBSERVATIONS"
        verify_sources(case)
        verify_runtime(frozen)
    except (ValueError, KeyError, OSError) as error:
        summary["diagnostic"] = str(error)
        summary["primaryEligible"] = False
        summary["coverageComplete"] = False
    summary["accountableElapsedMillis"] = int((time.monotonic() - started) * 1000) + preparation_cost
    summary["overrunMillis"] = max(0, summary["accountableElapsedMillis"] - frozen["totalBudgetMillis"])
    if summary["overrunMillis"]:
        summary["primaryEligible"] = False
        summary["coverageComplete"] = False
    write_json(directory / "cell.json", summary)
    return summary


def summarize(output):
    frozen = read_json(output / "frozen.json")
    rows = []
    for case in frozen["cases"]:
        for seed in frozen["seeds"]:
            for mode in MODES:
                file = output / case["id"] / str(seed) / mode / "cell.json"
                if not file.exists():
                    rows.append({"caseId": case["id"], "seed": seed, "mode": mode, "diagnostic": "MISSING_CELL"})
                    continue
                row = read_json(file)
                universe_file = output / case["id"] / "prepared.json"
                universe = read_json(universe_file).get("universe", {}) if universe_file.exists() else {}
                known_ids = {statement["id"] for statement in universe.get("statements", [])}
                checked = set()
                for process in row.get("replayProcesses", []):
                    if not process["creditedWithinDeadline"]:
                        continue
                    replay_file = file.parent / f"{process['batchId']}.replay.json"
                    for receipt in read_json(replay_file)["records"]:
                        ids = set(receipt["creditedStatementIds"])
                        if not ids.issubset(known_ids) or (ids and not receipt["verified"]):
                            raise ValueError(f"Native replay extends beyond its checked frozen universe: {replay_file}")
                        checked.update(ids)
                if checked != set(row.pop("coveredStatementIds")):
                    raise ValueError(f"Cached cell count differs from raw native receipts: {file}")
                row["coveredStatements"] = len(checked)
                row.pop("runnerProcess", None)
                row.pop("replayProcesses", None)
                row["omissions"] = json.dumps(row.get("omissions", {}), sort_keys=True)
                row["symbolicDiagnostics"] = json.dumps(row.get("symbolicDiagnostics", []), sort_keys=True)
                rows.append(row)
    columns = sorted(set().union(*(row.keys() for row in rows)))
    with (output / "summary.csv").open("w", newline="", encoding="utf-8") as file:
        writer = csv.DictWriter(file, fieldnames=columns)
        writer.writeheader()
        writer.writerows(rows)
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="operation", required=True)
    run = subparsers.add_parser("run")
    run.add_argument("manifest", type=Path)
    run.add_argument("output", type=Path)
    run.add_argument("--distribution", type=Path, required=True)
    run.add_argument("--adapter", type=Path, required=True)
    run.add_argument("--node", default="node")
    table = subparsers.add_parser("summarize")
    table.add_argument("output", type=Path)
    options = parser.parse_args()
    if options.operation == "summarize":
        summarize(options.output.resolve())
        return
    frozen = freeze(options.manifest.resolve(), options.output.resolve(), options.distribution.resolve(),
                    options.adapter.resolve(), options.node)
    for case in frozen["cases"]:
        for seed in frozen["seeds"]:
            modes = list(MODES)
            random.Random(seed).shuffle(modes)
            for mode in modes:
                result = run_cell(frozen, case, seed, mode, options.output.resolve())
                print(case["id"], seed, mode, result.get("symbolicStatus"), len(result["coveredStatementIds"]), flush=True)
    summarize(options.output.resolve())


if __name__ == "__main__":
    main()
