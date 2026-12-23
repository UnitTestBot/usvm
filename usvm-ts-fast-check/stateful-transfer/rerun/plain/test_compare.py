"""Regression checks for paired denominators and credit assignment."""
import unittest

from compare import paired, summarize


def observed(sites, *, hit=False):
    return dict(checked=True, branches=sites, hit=hit)


class PairedCoverageTest(unittest.TestCase):
    def test_distinguishes_seed_from_union_and_keeps_losses(self):
        cases = {("one", 1): dict(P=observed(["a"]), G=observed(["a", "b"], hit=True)),
                 ("one", 2): dict(P=observed(["b"], hit=True), G=observed(["a"])),
                 ("two", 1): dict(P=observed(["a"]), G=observed([]))}

        result = paired(cases, {"one": 10, "two": 4})

        coverage = result["branches"]
        self.assertEqual(coverage["trials"]["denominator"], 24)
        self.assertEqual(coverage["union"]["denominator"], 14)
        self.assertEqual(coverage["trials"]["gained"], 2)
        self.assertEqual(coverage["trials"]["lost"], 2)
        self.assertEqual(coverage["union"]["gained"], 0)
        self.assertEqual(coverage["union"]["lost"], 1)
        self.assertEqual(result["target"]["union"]["common"], 1)
        self.assertEqual(result["target"]["trials"]["common"], 0)
        self.assertEqual([coverage[k] for k in ("wins", "ties", "losses")], [1, 1, 1])

    def test_missing_campaign_contributes_no_observation(self):
        p = dict(observed(["a"]), arm="P", firstArm="P", strict=True, prefix="digest", counts={"pbt": 500})
        g = dict(checked=False, arm="G", label="failed", branches=["b"], error="no campaign")
        cases = {("one", 1): dict(P=p, G=g)}

        result, details, _ = summarize("test", cases, {"one": 6}, direct=False)

        self.assertEqual(result["scheduled"]["branches"]["trials"]["lost"], 1)
        self.assertIsNone(details[0]["GOutcomes"])
        self.assertEqual(result["matched"]["n"], 0)
        self.assertEqual(result["failed"], ["failed"])

    def test_target_is_not_branch_or_property_count(self):
        p = dict(observed(["a", "b"]), arm="P", firstArm="G", strict=True, prefix="digest", counts={"pbt": 500})
        g = dict(observed(["a", "b", "c"], hit=True), arm="G", prefix="digest", counts={"pbt": 160},
                 strict=False, wallMs=18200, prefixBranches=["a"], prefixTarget=False,
                 firstTimes={"a": 2300, "b": 7100, "c": 8750}, first={"at": 7100})

        result, details, _ = summarize("test", {("one", 1): dict(P=p, G=g)}, {"one": 8}, direct=False)

        self.assertEqual(result["matched"]["n"], 1)
        self.assertEqual(result["strict"]["n"], 0)
        self.assertEqual(result["hybridProcessWithin18s"]["n"], 0)
        self.assertEqual(details[0]["hybridExceedsFinalPbtMs"], 8750)
        self.assertEqual(details[0]["hybridTargetMs"], 7100)
        self.assertEqual(result["prefixVsHybrid"]["branches"]["union"]["gained"], 2)
        self.assertEqual(result["matched"]["branches"]["union"]["gained"], 1)


if __name__ == "__main__":
    unittest.main()
