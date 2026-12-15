"""Integrity checks on saved fixed-prefix Node and campaign records, with no reruns."""
from copy import deepcopy
import gzip
import json
from pathlib import Path
import sys
import unittest

from campaign import ARMS, compare, inspect_artifact, read
from node_panel import inspect, jobs
from results import coverage, paired_time, times


class AuditTest(unittest.TestCase):
    def setUp(self):
        self.data = deepcopy(attempts)

    def test_direct_prefix(self):
        direct = next(row for row in self.data if row['mode'] == 'direct')
        direct['response']['prefix'][0][0] += 1

        with self.assertRaisesRegex(ValueError, 'input mismatch'):
            inspect(job, self.data)

    def test_count(self):
        row = next(row for row in self.data if row['mode'] == 'batch')
        row['coverage']['admitted'] -= 1

        with self.assertRaisesRegex(ValueError, 'count'):
            inspect(job, self.data)

    def test_line_hits(self):
        row = next(row for row in self.data if row['mode'] == 'batch')
        hits = row['coverage']['statements'][0]['hits']
        hits[next(iter(hits))] += 1

        result = inspect(job, self.data)

        self.assertFalse(result['same']['statements'])

    def test_incomplete(self):
        req = read(folder / 'request.json')
        artifact = read(folder / 'campaign.json')
        proc = read(folder / 'process.json')
        proc.update(started='2026-12-14T10:00:00+00:00', finished='2026-12-14T10:00:01+00:00', wallMs=1000)
        original = inspect_artifact(req, artifact, proc)
        artifact['result']['concrete']['inputExport']['records'].pop()

        candidate = inspect_artifact(req, artifact, proc)
        pair = compare('client', ARMS, dict(original=original, candidate=candidate))

        self.assertTrue(original['completePrefix'])
        self.assertFalse(pair['sameFeedback'])
        self.assertFalse(pair['verified'])

    def test_different_guidance(self):
        req = read(folder / 'request.json')
        artifact = read(folder / 'campaign.json')
        proc = read(folder / 'process.json')
        proc.update(started='2026-12-14T10:00:00+00:00', finished='2026-12-14T10:00:01+00:00', wallMs=1000)
        original = inspect_artifact(req, artifact, proc)
        artifact['result']['symbolic']['edgeGuidance']['initialGoals'].append({'test': True})

        candidate = inspect_artifact(req, artifact, proc)
        pair = compare('client', ARMS, dict(original=original, candidate=candidate))

        self.assertFalse(pair['sameFeedback'])
        self.assertFalse(pair['same']['initialGuidance'])

    def test_clock_gap(self):
        row = dict(pair=dict(clockGapMs=dict(original=0, candidate=1000)))

        self.assertEqual(times([row])['wallMs']['n'], 0)

    def test_confirmed_violation_outside_coverage_sample(self):
        ok = dict(checked=True, hit=False, branches=['a'], standard100Branches=[], standard100Target=False,
                  prefixBranches=[], prefixTarget=False)
        failed = dict(checked=False, confirmedViolation=True)
        row = dict(term='case', seed=1, denominator=2, scores=dict(P=ok, original=ok, candidate=failed))

        counts = coverage([row])['candidate']

        self.assertEqual(counts['confirmedViolations'], 1)
        self.assertEqual(counts['checked'], 0)

    def test_paired_median(self):
        triples = [('a', 50, 40), ('b', 90, 10), ('c', 1, 5)]

        result = paired_time(triples)

        self.assertEqual(result['medianSaving'], 10)
        self.assertEqual((result['wins'], result['ties'], result['losses']), (2, 0, 1))


if __name__ == '__main__':
    plain, node = map(Path, sys.argv[1:])
    job = next(jobs(plain))
    attempts = json.loads(gzip.decompress((node / '00.json.gz').read_bytes()))
    folder = plain / 'eight/main/prosemirror-edit/2-G'
    unittest.main(argv=sys.argv[:1])
