"""Negative controls for the study scorer. No campaigns are launched."""
from copy import deepcopy
import sys
from pathlib import Path
import unittest

from admission import groups_for
from audit import load_checks, read, trial, verify_plan
from compare import compare, supported


class EvidenceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jobs = verify_plan(BASE)
        cls.checks = load_checks(BASE)
        key = ("priority-queue", 343172429)
        cls.group = cls.jobs[key]
        folder = BASE / cls.group["G"]["label"]
        cls.req = read(folder / "request.json")
        cls.artifact = read(folder / "campaign.json")

    def test_other_source(self):
        altered = deepcopy(self.artifact)
        altered["result"]["symbolicInputReplays"][0]["candidate"]["sources"][0]["sha256"] = "wrong"

        with self.assertRaises((AssertionError, ValueError)):
            groups_for(self.checks, {"arm":"G"}, self.req, altered)

    def test_after_deadline(self):
        altered = deepcopy(self.artifact)
        altered["result"]["pbtReceivedAtMillis"] = 18001
        for event in altered["result"]["symbolicInputReplays"]:
            event["nativeValidationFinishedAtMillis"] = 18001

        row = {"arm":"G"}
        groups_for(self.checks, row, self.req, altered)

        self.assertEqual(row["prefixSize"], 0)
        self.assertEqual(row["symbolicCount"], 0)
        self.assertGreaterEqual(row["discarded"], 160)

    def test_changed_observer_hash(self):
        altered = deepcopy(self.artifact)
        entry = altered["result"]["symbolicInputReplays"][0]
        entry["replay"]["coverage"]["identity"]["sourceSha256"].clear()

        with self.assertRaises(AssertionError):
            groups_for(self.checks, {"arm":"G"}, self.req, altered)

    def test_wrong_selector(self):
        altered = deepcopy(self.artifact)
        altered["skipKnownPbtInputs"] = False

        with self.assertRaises(AssertionError):
            groups_for(self.checks, {"arm":"G"}, self.req, altered)

    def test_missing_symbolic_evidence(self):
        key = ("binary-search", 343172429)
        run = trial(BASE, None, self.checks, self.jobs[key])

        self.assertFalse(run["U"]["checked"])
        self.assertFalse(run["U"]["strict"])
        self.assertEqual(run["U"]["branches"], [])
        self.assertTrue(run["G"]["checked"])
        self.assertFalse(run["G"]["strict"])
        self.assertEqual(run["G"]["prefixBranches"], run["G"]["branches"])

    def test_equal_counts_different_outcomes(self):
        a = dict(conditional=True, branches=dict(P={"1-1"}, G={"1-0"}), hits=dict(P=True, G=False))

        stats = compare([a], "G", "P")

        self.assertEqual(stats["sameCount"], 1)
        self.assertEqual(stats["sameSet"], 0)
        self.assertEqual(stats["added"], 1)
        self.assertEqual(stats["missed"], 1)
        self.assertEqual(stats["targetsLost"], 1)

    def test_exclude_unsupported_as_a_pair(self):
        group = {a: dict(status="SOLVER_UNKNOWN") for a in "USG"}
        group["G"]["evidence"] = "UNSUPPORTED"

        self.assertTrue(supported(group))
        for arm in "USG":
            changed = deepcopy(group)
            changed[arm]["status"] = "UNSUPPORTED"

            self.assertFalse(supported(changed))

    def test_mismatched_solver_limit(self):
        request = dict(self.req, solverTimeoutMillis=1000)

        with self.assertRaises(AssertionError):
            groups_for(self.checks, {"arm":"G"}, request, self.artifact)


if __name__ == "__main__":
    BASE = Path(sys.argv.pop(1)).resolve()
    unittest.main()
