import unittest

import run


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
