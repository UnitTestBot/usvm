"""Exercise the shared clock and paired differences without running either engine."""
from copy import deepcopy
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

import limits
import limits_score
from launch import read


class SharedClockTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.blocks = limits.schedule(BASES)
        base, original, first = cls.blocks[0]
        job, _ = next((job, raw) for job,raw in first if job["arm"] == "G" and job["solverTimeoutMillis"] == 250)
        cls.folder = base / job["label"]
        cls.clock = read(cls.folder / "clock.json")
        cls.process = read(cls.folder / "process.json")
        cls.trial = {"P":original["P"], "G":dict(cls.process, checked=True, **cls.clock["state"])}

    def with_clock(self, clock):
        def get(path):
            if path == self.folder / "clock.json":
                return clock
            return read(path)
        with patch.object(limits_score, "read", get):
            return limits_score.check_clock(BASES[0], self.trial, "G")

    def test_balanced(self):
        raw = [[j["solverTimeoutMillis"] for j,d in jobs] for b,t,jobs in self.blocks]
        periods = [tuple(order[::3]) for order in raw]

        for order in limits.ORDERS:
            self.assertEqual(periods.count(order), 4)
        for group in raw:
            self.assertEqual(sorted(group), sorted(limits.LIMITS * 3))

    def test_guard(self):
        complete = dict(status="SOLVER_UNKNOWN", stop="COMPLETED", prefixSize=160)
        bound = 16_000 * limits.NS_PER_MS

        self.assertTrue(limits.eligible(complete, bound))
        self.assertTrue(limits.eligible(dict(complete, status="ENGINE_FAILURE"), bound))
        self.assertFalse(limits.eligible(complete, bound + 1))
        for update in (dict(status="UNSUPPORTED"), dict(status="NO_VIOLATION_REACHED"),
                       dict(stop="DEADLINE"), dict(prefixSize=159)):
            self.assertFalse(limits.eligible(dict(complete, **update), bound))

    def test_real_credit(self):
        fields, output = self.with_clock(self.clock)

        self.assertTrue(fields["credited"])
        self.assertEqual(output["runs"], 100_000)

    def test_unsupported_drops_all_limits_but_unknown_stays(self):
        trials = {label:{a:dict(status="SOLVER_UNKNOWN") for a in "USG"} for label in limits_score.FRESH}
        trials["250"]["G"]["evidence"] = "UNSUPPORTED"

        self.assertEqual(limits_score.unsupported_limits(trials), [])
        for label in limits_score.FRESH:
            for arm in "USG":
                changed = deepcopy(trials)
                changed[label][arm]["status"] = "UNSUPPORTED"

                self.assertEqual(limits_score.unsupported_limits(changed), [label])

    def test_late_results_do_not_count_towards_external_budget(self):
        late = dict(arm="G", conditional=True, denominator=2, status="SOLVER_UNKNOWN", stop="COMPLETED",
                    checked=True, strict=False, hint=True, unresolved=1, unknownChecks=1, edges=["1-0"],
                    hit=True, attempted=False, credited=False, withinBudget=False, added=[], goalAdded=False,
                    pMissed=["1-0"], beyondP=[])

        result = limits_score.summarize_group([late])["G"]

        self.assertEqual(result["total"], 1)
        self.assertEqual(result["fallback"]["deliveredTotal"], 0)
        self.assertEqual(result["fallback"]["deliveredTargets"], 0)
        self.assertEqual(result["fallback"]["remaining"], 1)

    def test_spent_budget(self):
        clock = dict(self.clock, elapsedNs=18_000 * limits.NS_PER_MS + 1)

        fields, output = self.with_clock(clock)

        self.assertFalse(fields["credited"])
        self.assertIsNone(output)

    def test_cannot_skip_fallback_record(self):
        clock = dict(self.clock, fallback=None)

        with self.assertRaises(AssertionError):
            self.with_clock(clock)

    def test_restart_must_use_same_seed(self):
        clock = deepcopy(self.clock)
        clock["fallback"]["output"]["seed"] += 1

        with self.assertRaises(AssertionError):
            self.with_clock(clock)

    def test_no_clock_reversal(self):
        clock = dict(self.clock, elapsedNs=self.clock["decisionNs"] - 1)

        with self.assertRaises(AssertionError):
            self.with_clock(clock)

    def test_record_identity(self):
        for field in ("process", "request"):
            clock = dict(self.clock, **{field:"wrong"})

            with self.assertRaises(AssertionError):
                self.with_clock(clock)

    def test_swap_outcome_and_status(self):
        before = dict(arm="G", term="x", seed=1, conditional=True, denominator=2,
                      edges=["1-0"], status="SOLVER_UNKNOWN", hit=True)
        after = dict(before, edges=["1-1"], status="TIMEOUT", hit=False)

        diff = limits_score.difference([before], [after])

        self.assertEqual(diff["added"], 1)
        self.assertEqual(diff["lost"], 1)
        self.assertEqual(diff["unchanged"], 0)
        self.assertEqual(diff["targetsLost"], 1)
        self.assertEqual(diff["fromUnknown"], {"TIMEOUT":1})


if __name__ == "__main__":
    BASES = [Path(sys.argv.pop(1)).resolve() for _ in range(2)]
    unittest.main()
