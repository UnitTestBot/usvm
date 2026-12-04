import unittest
from copy import deepcopy
from unittest.mock import patch

import run
from crossed_replay import crossed_inputs


class MeasurementStatusTest(unittest.TestCase):
    def test_incomplete_capture_cannot_be_reported_as_measured(self):
        passed = {"verified": 2, "offered": 2, "failed": 0, "omitted": 0}
        partial = dict(passed, verified=1, failed=1)
        missing = dict(passed, omitted=1)

        def treatments(pbt, usvm):
            return {"pbt": {"batch": pbt}, "usvm": {"batch": usvm, "symbolicStatus": "NO_VIOLATION_REACHED"}}

        self.assertEqual(run.measurement_status(passed, passed, treatments(passed, passed)), "MEASURED")
        self.assertEqual(run.measurement_status(passed, passed), "NO_UNVISITED_CONTRACT")
        self.assertEqual(run.measurement_status(passed, None), "PREFIX_INCOMPLETE")
        self.assertEqual(run.measurement_status(missing, passed), "INCOMPLETE")
        self.assertEqual(run.measurement_status(passed, passed, treatments(passed, None)), "INCOMPLETE")
        self.assertEqual(run.measurement_status(passed, passed, treatments(partial, passed)), "INCOMPLETE")
        self.assertEqual(run.measurement_status(passed, passed, treatments(passed, missing)), "INCOMPLETE")

    def test_empty_replay_needs_a_successful_symbolic_completion(self):
        empty = {"verified": 0, "offered": 0, "failed": 0, "omitted": 0}
        passing = dict(empty, verified=1, offered=1)

        self.assertTrue(run.complete_symbolic(empty, "NO_VIOLATION_REACHED"))
        self.assertFalse(run.complete_symbolic(empty, "ENGINE_FAILURE"))
        self.assertFalse(run.complete_symbolic(empty, "UNSUPPORTED"))
        self.assertFalse(run.complete_symbolic(empty, "TIMEOUT"))
        self.assertTrue(run.complete_symbolic(passing, "TIMEOUT"))

    def test_an_empty_admitted_pbt_prefix_cannot_choose_operations(self):
        empty = {"verified": 0, "offered": 0, "failed": 0, "omitted": 0}
        passing = dict(empty, verified=1, offered=1)

        self.assertEqual(run.measurement_status(passing, empty), "PREFIX_INCOMPLETE")
        self.assertEqual(run.measurement_status(empty, passing), "INCOMPLETE")

    def test_original_hybrid_keeps_empty_failed_phase_and_a_native_concrete_stop_distinct(self):
        complete = {"verified": 1, "offered": 1, "failed": 0, "omitted": 0, "ids": ["covered"]}
        empty = {"verified": 0, "offered": 0, "failed": 0, "omitted": 0, "ids": []}
        cell = {"mode": "SEQUENTIAL", "status": "ARTIFACT", "process": {"exitCode": 0},
                "batches": {"pbt": complete, "symbolic": empty}}

        unsupported = run.original_cell(dict(cell, symbolicStatus="UNSUPPORTED"))
        self.assertFalse(unsupported["replayComplete"])
        self.assertEqual(unsupported["coveredCount"], 1)
        unverified_fault = run.original_cell(dict(cell, concreteViolation=True))
        self.assertFalse(unverified_fault["replayComplete"])
        cell["batches"]["pbt"]["verifiedViolations"] = 1
        complete_fault = run.original_cell(dict(cell, concreteViolation=True))
        self.assertTrue(complete_fault["replayComplete"])

    def test_grants_coverage_only_to_confirmed_unique_source_bound_crossings(self):
        case = {"sourceRoot": "/fixture", "property": {"id": "p"}, "sourceSha256": {"source.ts": "pinned"}}
        sources = [{"module": "source.ts", "sha256": "pinned"}]
        coverage = {"propertyId": "p", "admittedInvocations": 1,
                    "identity": {"manifestSha256": "registered", "sourceSha256": {"/fixture/source.ts": "pinned"}},
                    "provenance": {"sourceRoots": ["/fixture"], "request": {"admittedOnly": True}}}
        inputs = [{"kind": "boolean", "value": True}]
        completed = [{"kind": "boolean", "value": False}]
        emitted = {"candidate": {"inputs": inputs, "sources": sources, "propertyId": "p",
                                 "manifestSha256": "registered", "provenance": "usvm:goal-crossing"},
                   "replay": {"outcome": "HOLDS", "admission": "ADMITTED", "coverage": coverage},
                   "completedWithinDeadline": True}
        already_completed = dict(emitted, candidate=dict(emitted["candidate"], inputs=completed))
        result = {
            "symbolic": {"completedInputs": [{"inputs": completed}], "edgeGuidance": {"replays": [
                {"inputs": value, "crossedBeforeCompletion": True, "status": "CONFIRMED"}
                for value in (inputs, completed)]}},
            "symbolicGoalReplays": [emitted, already_completed, emitted],
        }

        candidates, counts = crossed_inputs(result, case, [])
        self.assertEqual(candidates, [{"inputs": inputs, "admission": "ADMITTED", "outcome": "HOLDS"}])
        self.assertEqual(counts, {"confirmed": 2, "receipts": 3, "duplicates": 2, "alreadyCompleted": 1, "omitted": 0})

        altered = deepcopy(emitted)
        altered["replay"]["coverage"]["identity"]["sourceSha256"]["/fixture/source.ts"] = "stale"
        result["symbolicGoalReplays"] = [altered, already_completed]
        candidates, counts = crossed_inputs(result, case, [])
        self.assertEqual(candidates, [])
        self.assertEqual(counts["omitted"], 1)

        result["symbolicGoalReplays"] = []
        self.assertEqual(crossed_inputs(result, case, [])[1]["omitted"], 1)

    def test_terminal_parser_sees_neither_crossed_records_nor_their_confirmation_trace(self):
        crossed = {"crossedBeforeCompletion": True, "inputs": ["crossed"]}
        terminal = {"crossedBeforeCompletion": False, "inputs": ["terminal"]}
        original = {"result": {"symbolicGoalReplays": [{"receipt": "crossed"}],
                               "symbolicInputReplays": [{"receipt": "terminal"}],
                               "symbolic": {"edgeGuidance": {"replays": [crossed, terminal]}}}}
        snapshot = deepcopy(original)
        expected = {"result": {"symbolicInputReplays": [{"receipt": "terminal"}],
                               "symbolic": {"edgeGuidance": {"replays": [terminal]}}}}

        with patch.object(run, "replay_inputs", return_value=([], {})) as shared:
            self.assertEqual(run.terminal_replay_inputs(original), ([], {}))
            shared.assert_called_once_with(expected)
        self.assertEqual(original, snapshot)

    def test_original_coverage_includes_crossed_ids_and_keeps_missing_crossings_partial(self):
        def batch(ids, omitted=0):
            return {"ids": ids, "offered": len(ids), "verified": len(ids), "failed": 0, "omitted": omitted}

        for mode in ("SEQUENTIAL", "COVERAGE_FEEDBACK"):
            cell = {"mode": mode, "status": "ARTIFACT", "process": {}, "symbolicStatus": "TIMEOUT",
                    "batches": {"pbt": batch(["common"]), "symbolic": batch(["common", "terminal"]),
                                "crossed": batch(["common", "crossed"])}}
            result = run.original_cell(cell)
            self.assertTrue(result["replayComplete"])
            self.assertEqual(result["coveredIds"], ["common", "crossed", "terminal"])

            cell["batches"]["crossed"] = batch([], omitted=1)
            result = run.original_cell(cell)
            self.assertFalse(result["replayComplete"])
            self.assertEqual(result["coveredIds"], ["common", "terminal"])

    def test_unsupported_captured_record_is_counted_only_once(self):
        sources = {"property.ts": "a" * 64}
        concrete = {"inputExport": {"verifiedSources": [{"module": "property.ts", "sha256": "a" * 64}],
                                    "droppedInvocations": 0, "pendingInvocations": 0, "unsupportedInputs": 1,
                                    "records": [{"phase": "shrink", "admission": "admitted",
                                                 "input": {"status": "unsupported"}, "outcome": "holds"}]}}

        inputs, missing = run.captured_pbt(concrete, sources)

        self.assertEqual(inputs, [])
        self.assertEqual(missing, 1)


if __name__ == "__main__":
    unittest.main()
