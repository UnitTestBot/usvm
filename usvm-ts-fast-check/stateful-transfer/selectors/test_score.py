import copy
import unittest

from score import first_steps, row


class ScoreTest(unittest.TestCase):
    def setUp(self):
        self.run = dict(term='sample', seed=23, arm='NEAR', stepLimit=3500, steps=60,
                        solver=dict(backend='YICES', timeoutMillis=250, symbolicTimeoutMillis=60000,
                                    useSoftConstraints=True, checks=5, unknownChecks=0,
                                    unresolvedHardQueries=0, failedChecks=0),
                        status='NO_VIOLATION_REACHED', omitted=0, replay=0, replayStatus=[],
                        pruned=0, closed=False, mapping='PARTIAL', initial=3, remaining=2,
                        events=[dict(step=i, args=[n], outcome='HOLDS') for i, n in [(12, 1), (27, 1), (60, 2)]])
        self.checked = dict(term='sample', seed=23, arm='NEAR', initial=['a'], added=['b', 'd'],
                            branches=['a', 'b', 'd'],
                            events=[dict(inputs=[1], branches=['a', 'b'], added=['b']),
                                    dict(inputs=[1], branches=['a', 'b'], added=[]),
                                    dict(inputs=[2], branches=['d'], added=['d'])])
        self.protocol = dict(cap=3500, targets={'sample:23': dict(initial=['a'], target=['b', 'c'])})

    def test_repeats_extra_outcome_and_miss(self):
        result, events = row(self.run, self.checked, self.protocol)

        self.assertEqual(result['retained'], 1)
        self.assertEqual(result['extra'], 1)
        self.assertEqual(result['mean'], (12 + 3500) / 2)
        self.assertEqual([e['step'] for e in events], [12, None])

    def test_empty_target_does_not_become_zero_cost(self):
        self.protocol['targets']['sample:23']['target'] = []

        result, events = row(self.run, self.checked, self.protocol)

        self.assertIsNone(result['mean'])
        self.assertEqual(events, [])

    def test_engine_failure_is_not_success(self):
        self.run.update(events=[], status='ENGINE_FAILURE')
        self.checked.update(events=[], branches=['a'], added=[])

        result, _ = row(self.run, self.checked, self.protocol)

        self.assertEqual(result['mean'], 3500)
        self.assertEqual(result['status'], 'ENGINE_FAILURE')

    def test_false_can_follow_full_coverage(self):
        self.run['events'][1]['outcome'] = 'FALSE'
        self.checked['events'][1]['value'] = False

        found, witness = first_steps(self.run, self.checked)

        self.assertEqual(found['b'], 12)
        self.assertEqual(witness, 27)

    def test_wrong_order_and_fabricated_hits_rejected(self):
        for field, value in [('inputs', [6]), ('added', ['c']), ('value', False)]:
            wrong = copy.deepcopy(self.checked)
            wrong['events'][0][field] = value

            with self.assertRaises(AssertionError):
                first_steps(self.run, wrong)


if __name__ == '__main__':
    unittest.main()
