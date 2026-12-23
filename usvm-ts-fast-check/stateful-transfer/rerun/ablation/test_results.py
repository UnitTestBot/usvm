"""Small invariants for the ablation analysis, independent of measured effect sizes."""
from copy import deepcopy
from pathlib import Path
import sys
import unittest

from controls import rows
from observations import ARMS, BUDGET, checked_duplicates, read
from results import area, changes, coverage, curve, full_match, paired, progress, threshold


def sample(*, seed=1, term="case"):
    shared = dict(checked=True, strict=True, denominator=10, seed=seed, term=term)
    prefix = dict(shared, arm="P", branches=["a", "b"], prefixBranches=["a"], prefix="x",
                  prefixTarget=False, hit=True, firstTimes={"a": 50, "b": 75}, targetMs=75)
    alone = dict(shared, arm="U", branches=["b"], hit=False, firstTimes={"b": 1200}, targetMs=None)
    hybrid = dict(shared, arm="G", prefix="x", hint=True, hit=True,
                  branches=["a", "c"], firstTimes={"a": 250, "c": 1500}, targetMs=1500)
    return dict(P=prefix, U=alone, G=hybrid)


class CoverageTests(unittest.TestCase):
    def test_seed_union_preserves_program_identity(self):
        cases = [sample(), sample(seed=2), sample(term="other")]

        result = coverage(cases, "G")

        self.assertEqual((result["unique"], result["denominator"]), (4, 20))
        self.assertEqual((result["observations"], result["possible"]), (6, 30))

    def test_equal_counts_can_hide_replacements(self):
        result = changes([sample()], "union", "G")

        self.assertEqual(result["ties"], 1)
        self.assertEqual(result["added"], [["case", 1, "c"]])
        self.assertEqual(result["lost"], [["case", 1, "b"]])
        self.assertEqual(result["newHits"], [["case", 1]])

    def test_earlier_requires_two_successes(self):
        result = paired([("x", None, 20), ("y", 1100, 1200), ("z", 900, 200), ("x", 100, 50)])

        self.assertEqual(result["n"], 3)
        self.assertEqual(result["medianSaving"], 50)
        self.assertEqual((result["wins"], result["losses"]), (2, 1))

    def test_deadline_and_area(self):
        row = sample()["G"]
        row.update(firstTimes={"a": 0, "c": BUDGET}, elapsedMs=BUDGET, wallMs=BUDGET + 200, targetMs=BUDGET)

        normal, moved = curve([row]), curve([row], conservative=True)

        self.assertEqual(area(row["firstTimes"]), 1)
        self.assertEqual(normal["aucPct"], 10)
        self.assertEqual(normal["at"]["18000"], dict(outcomes=2, targets=1))
        self.assertEqual(moved["at"]["18000"], dict(outcomes=1, targets=0))
        self.assertEqual(moved["targetWaitMs"], BUDGET)

    def test_thresholds_use_observed_union(self):
        result = progress([sample()], "PUG", conservative=False)

        self.assertEqual(threshold([1, 2], 3, pct=50), 2)
        self.assertIsNone(threshold([1, 2], 3, pct=75))
        self.assertEqual(result["half"]["arms"]["G"]["success"]["median"], 1500)
        self.assertEqual(result["all"]["arms"]["G"]["success"]["n"], 0)
        self.assertEqual(result["extra"]["arms"]["U"]["success"]["median"], 1200)

    def test_fallback_and_short_prefix(self):
        pair = sample()
        self.assertTrue(full_match(pair))

        pair["G"]["hint"] = False
        self.assertFalse(full_match(pair))

        pair["G"].update(hint=True, prefix=None)
        self.assertFalse(full_match(pair))


class EvidenceTests(unittest.TestCase):
    def test_direct_reference(self):
        observed = rows(folder / "controls")
        self.assertEqual(len(observed), 54)
        for row in observed:
            self.assertEqual(set(row["firstTimes"]), set(row["branches"]))
            self.assertLessEqual(set(row["prefixBranches"]), set(row["branches"]))

    def test_order(self):
        jobs = read(folder / "plan.json")["jobs"]
        for name, arms in ARMS.items():
            panel = [job for job in jobs if job["panel"] == name]
            for arm in arms:
                cells = [job["position"] for job in panel if job["arm"] == arm]
                self.assertEqual(set(cells), set(range(len(arms))))
                self.assertEqual(len({cells.count(i) for i in cells}), 1)

    def test_wrong_duplicate(self):
        record = next(folder.glob("eight/angular-grid/*/G/campaign.json"))
        campaign = read(record)
        self.assertGreater(checked_duplicates(campaign), 0)

        changed = deepcopy(campaign)
        result = changed["result"]
        skip = next(x for x in result["nativeReplayQueue"] if x.get("deferredReplay") == "SKIPPED_PBT_DUPLICATE")
        result["symbolic"]["completedInputs"][skip["inputIndices"][0]]["inputs"][0]["bits"] = "0000000000000001"

        with self.assertRaisesRegex(AssertionError, "Skipped tuple differs"):
            checked_duplicates(changed)


if __name__ == "__main__":
    folder = Path(sys.argv.pop(1))
    unittest.main()
