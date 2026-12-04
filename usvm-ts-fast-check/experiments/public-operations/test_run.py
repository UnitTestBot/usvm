import unittest

import run


class MeasurementStatusTest(unittest.TestCase):
    def test_incomplete_capture_cannot_be_reported_as_measured(self):
        passed = {"verified": 2, "offered": 2, "failed": 0, "omitted": 0}
        partial = dict(passed, verified=1, failed=1)
        missing = dict(passed, omitted=1)

        self.assertEqual(run.measurement_status(passed, passed, {"pbt": passed, "usvm": passed}), "MEASURED")
        self.assertEqual(run.measurement_status(passed, passed), "NO_UNVISITED_CONTRACT")
        self.assertEqual(run.measurement_status(passed, None), "PREFIX_INCOMPLETE")
        self.assertEqual(run.measurement_status(missing, passed), "INCOMPLETE")
        self.assertEqual(run.measurement_status(passed, passed, {"pbt": passed, "usvm": None}), "INCOMPLETE")
        self.assertEqual(run.measurement_status(passed, passed, {"pbt": partial, "usvm": passed}), "INCOMPLETE")
        self.assertEqual(run.measurement_status(passed, passed, {"pbt": passed, "usvm": missing}), "INCOMPLETE")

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
