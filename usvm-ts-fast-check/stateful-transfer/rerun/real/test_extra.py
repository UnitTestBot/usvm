"""Timing eligibility tests. No native process or archive is required."""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from frozen import PANELS
from timing_extra import stamp_run, summarize


def baseline():
    return dict(digest="same", PBT160=dict(branches=["initial"]), PBT10000=dict(branches=["initial"]))


def sample(arm, seed, when):
    row = dict(arm=arm, panel="main", term="program", seed=seed, eligible=True, strict=True,
               flags=0, loadUnavailable=0, pbtMs=2000, elapsedMs=18000, wallMs=18200, digest="same",
               branches=["initial", "extra"], events=[], late=0, omissions={"symbolicUncheckedInputs": 0})
    if arm != "P":
        row["events"] = [dict(at=when, added=["extra"], branches=["extra"])]
    return row


class ExtraTimingTests(unittest.TestCase):
    def test_campaign_boundary_and_process_clock(self):
        row = sample("G", seed=1, when=18000)

        times = stamp_run(row, baseline())

        self.assertEqual(times["extra"], (18000, 1))
        self.assertTrue(row["comparable"])
        self.assertFalse(row["wallInBudget"])

    def test_late_event_and_late_batch(self):
        for arm in ("P", "H"):
            row = sample(arm, seed=1, when=18001)
            row["elapsedMs"] = 18500
            if arm == "P":
                row["pbtMs"] = 18001

            times = stamp_run(row, baseline())

            self.assertEqual(times, {})
            self.assertFalse(row["verifiedInBudget"])

    def test_equal_counts_are_insufficient(self):
        refs = {("main", "program", seed): baseline() for seed in range(PANELS["main"])}
        rows = [sample(arm, seed=seed, when=7000 if arm == "G" else 8000)
                for _, _, seed in refs for arm in "PSGH"]
        different = rows[3]
        different["branches"] = ["initial", "another"]
        different["events"] = [dict(at=7000, added=["another"], branches=["another"])]
        rows[5]["eligible"] = False

        with TemporaryDirectory() as tmp:
            result = summarize(Path(tmp), rows, refs, "main")

        self.assertEqual(result["sameSets"], 22)
        self.assertEqual(result["differentSets"], 1)
        self.assertEqual(result["missingSets"], 1)
        self.assertEqual(result["timing"]["G-S"]["last"]["n"], 22)
        self.assertEqual(result["timing"]["G-S"]["last"]["median_ms"], -1000)


if __name__ == "__main__":
    unittest.main()
