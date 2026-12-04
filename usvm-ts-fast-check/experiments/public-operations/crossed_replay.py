"""Select distinct, source-bound inputs from confirmed early goal crossings."""
import json
from pathlib import Path


def input_key(inputs):
    return json.dumps(inputs, sort_keys=True)


def admitted_crossing(candidate, native, case):
    declaration = case["sourceSha256"]
    sources = candidate.get("sources") or []
    source_pins = {entry["module"]: entry["sha256"] for entry in sources}
    source_root = Path(case["sourceRoot"]).resolve()
    source_hashes = {str(source_root / module): digest for module, digest in declaration.items()}
    manifest_sha = candidate.get("manifestSha256")
    property_id = case["property"]["id"]
    coverage = native.get("coverage") or {}
    identity = coverage.get("identity") or {}
    provenance = coverage.get("provenance") or {}

    return (
        candidate.get("propertyId") == property_id
        and len(sources) == len(source_pins)
        and source_pins == declaration
        and bool(manifest_sha)
        and candidate.get("provenance") == "usvm:goal-crossing"
        and native.get("admission") == "ADMITTED"
        and native.get("outcome") == "HOLDS"
        and not native.get("diagnostic")
        and coverage.get("propertyId") == property_id
        and coverage.get("admittedInvocations") == 1
        and provenance.get("sourceRoots") == [str(source_root)]
        and provenance.get("request", {}).get("admittedOnly") is True
        and identity.get("manifestSha256") == manifest_sha
        and identity.get("sourceSha256") == source_hashes
    )


def crossed_inputs(result, case, completed_replays):
    symbolic = result.get("symbolic") or {}
    trace = symbolic.get("edgeGuidance") or {}
    confirmed = {
        input_key(item["inputs"]) for item in trace.get("replays", [])
        if item.get("crossedBeforeCompletion") and item.get("status") == "CONFIRMED"
    }
    completed = {input_key(item["inputs"]) for item in symbolic.get("completedInputs", [])}
    completed.update(input_key(item["inputs"]) for item in completed_replays)
    needed = confirmed - completed

    accepted = {}
    unexpected = set()
    duplicates = 0
    receipts = result.get("symbolicGoalReplays", [])
    for receipt in receipts:
        candidate = receipt["candidate"]
        inputs = candidate["inputs"]
        key = input_key(inputs)
        if key in completed or key in accepted:
            duplicates += 1
            continue
        if key not in needed:
            unexpected.add(key)
            continue
        native = receipt["replay"]
        if not receipt.get("completedWithinDeadline") or receipt.get("predictedOutcomes"):
            continue
        if admitted_crossing(candidate, native, case):
            accepted[key] = {"inputs": inputs, "admission": "ADMITTED", "outcome": "HOLDS"}

    counts = {"confirmed": len(confirmed), "receipts": len(receipts), "duplicates": duplicates,
              "alreadyCompleted": len(confirmed & completed), "omitted": len((needed - accepted.keys()) | unexpected)}
    return list(accepted.values()), counts
