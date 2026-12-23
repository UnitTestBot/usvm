"""Small offline checks for censoring, pair order and transfer accounting."""
import unittest

from latency import schedule
from latency_report import paired, trial
from report import partial_records


def sample(job):
    return dict(job, busy=False, branches=10 if job["name"] == "events" else 8,
                pbt=160, prefixDigest="paired", rows=[])


class DirectionTests(unittest.TestCase):
    def test_counterbalanced_order(self):
        jobs = list(schedule())
        policy = [job["policy"] for job in jobs]

        self.assertEqual(policy[::2], ["MIX", "HINT"] * 4 + ["MIX"])
        self.assertEqual(policy[1::2], ["HINT", "MIX"] * 4 + ["HINT"])
        self.assertEqual(len({(job["name"], job["seed"]) for job in jobs}), 9)

    def test_paired_gaps_and_missing(self):
        rows = [sample(job) for job in schedule()]
        for row in rows[:2]:
            row["rows"] = [dict(ms=1200, mask=5, value=True, phase="prefix"),
                           dict(ms=6000, mask=10, value=False, phase="symbolic")]
            row["official"] = 6000 if row["policy"] == "HINT" else 6500
        rows[2].update(error="incomplete", pbt=None)

        trials, pairs, events = paired(dict(trials=rows, budget=15000, prefix=160))

        self.assertEqual((len(trials), len(pairs), len(events)), (18, 9, 78))
        self.assertEqual(pairs[0]["delta_official"], -500)
        self.assertEqual(pairs[0]["MIX_result"], "delayed")
        self.assertEqual(pairs[0]["HINT_result"], "direct")
        self.assertFalse(pairs[1]["matched"])
        self.assertIsNone(pairs[1]["delta_official"])

    def test_late_confirmation_does_not_hide_an_earlier_false(self):
        row = sample(next(schedule()))
        row.update(confirmation="CONFIRMED_PROPERTY_VIOLATION", reportedAt=15001)
        row["rows"] = [dict(ms=14500, mask=5, value=False, phase="symbolic")]

        record, _ = trial(row, budget=15000)

        self.assertEqual(record["result"], "late_confirmation")
        self.assertEqual(record["first_false"], 14500)
        self.assertIsNone(record["official"])

    def test_charge_full_donor_cost(self):
        def run(arm, wall):
            return dict(name="events", seed=806311, arm=arm, wall=wall, rows=[])

        donor = run("S", wall=14000)
        partial = [run(arm, wall=2000) for arm in ("holds", "F", "seeded")]
        data = dict(runs=[donor, run("F", wall=15000)], partial=partial, budget=15000)

        record = next(partial_records(data))

        self.assertFalse(record["within_budget"])
        self.assertFalse(record["donor_valid"])
        self.assertEqual(record["charged_ms"], 16000)
        self.assertTrue(record["error"])


if __name__ == "__main__":
    unittest.main()
