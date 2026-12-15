'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { replay, scoreEdit } = require('./replay.cjs')
const histogram = require('./histogram/subject.cjs')
const queue = require('./queue/subject.cjs')

const input = {
  setup: { lowest: 1, values: Array(20).fill(1), subtracted: Array(40).fill(false) },
  query: [10000],
}
const prediction = { kind: 'short', pathCompleted: false, observation: { index: 0, values: [20, 20] } }

test('a confirmed observation does not imply a completed path or a passing later assertion', () => {
  const before = replay(histogram, input, { prediction })
  const edited = histogram.run(input.setup, input.query, 'strict-rank')

  assert.equal(before.status, 'completed')
  assert.equal(before.prediction.pathCompleted, false)
  assert.deepEqual(before.intermediate, { status: 'matched', distance: 0 })
  assert.equal(before.concrete.ok, true)
  assert.deepEqual(edited.observations, before.concrete.observations)
  assert.equal(edited.ok, false)
  assert.match(edited.failure, /Percentile mismatch/)
  assert.equal(scoreEdit(histogram, input, 'strict-rank'), 'detected')
  assert.deepEqual(replay(histogram, input, { prediction }), before)
})

test('observations are checked against the replayed state, not just the proposed query', () => {
  const stale = { ...prediction, observation: { index: 0, values: [12, 12] } }

  const wrongState = replay(histogram, input, { prediction: stale })
  const wrongQuery = replay(histogram, { ...input, query: [9999] }, { prediction })

  assert.equal(wrongState.intermediate.status, 'stale')
  assert.equal(wrongQuery.intermediate.status, 'missed')
  assert.equal(wrongQuery.intermediate.distance, -20)
})

test('a full prediction cannot override the concrete result', () => {
  const setup = { date: [1970, 1, 1], times: [[1, 2, 3], [0, 0, 1], [1, 2, 3], [23, 59, 59]] }
  const full = { kind: 'full', pathCompleted: true, expected: true }

  const result = replay(queue, { setup, query: [0, 1, 2, 3] }, { prediction: full })

  assert.equal(result.concrete.ok, false)
  assert.equal(result.predictionAgrees, false)
  assert.equal(result.intermediate, null)
  assert.ok(result.outcomes.length > 0)
  assert.ok(result.outcomes.every(id => /^src\/index\.ts:\d+:\d+:(true|false)$/.test(id)))
})

test('an expected throw is contradicted by a passing original check', () => {
  const full = { kind: 'full', pathCompleted: true, expected: null, expectedOutcome: 'THREW' }

  const record = replay(histogram, input, { prediction: full })

  assert.equal(record.concrete.ok, true)
  assert.equal(record.predictionAgrees, false)
})

test('an unknown short outcome cannot agree by default when the observation is missed', () => {
  const short = { ...prediction, pathCompleted: true, expectedOutcome: 'UNKNOWN' }

  const record = replay(histogram, { ...input, query: [100] }, { prediction: short })

  assert.equal(record.intermediate.status, 'missed')
  assert.equal(record.predictionAgrees, undefined)
})

test('rejected and expired proposals never invoke the property', () => {
  const subject = { ...histogram, run: () => assert.fail('unexpected execution') }

  const invalid = replay(subject, { ...input, query: [10001] })
  const expired = replay(subject, input, { now: () => 5, deadline: 5 })

  assert.equal(invalid.status, 'rejected')
  assert.equal(expired.status, 'skipped')
  assert.equal(invalid.concrete, null)
  assert.deepEqual(expired.outcomes, [])
})

test('late, failed and inconsistent executions receive no coverage', () => {
  const ticks = [0, 1, 5]
  const disagree = { ...histogram, run: (s, q, v, hit) => ({ ok: !hit, observations: [] }) }
  const broken = { ...histogram, run: () => { throw new Error('adapter failed') } }

  const late = replay(histogram, input, { now: () => ticks.shift(), deadline: 5 })
  const inconsistent = replay(disagree, input)
  const failed = replay(broken, input)

  assert.equal(late.status, 'late')
  assert.equal(inconsistent.status, 'inconsistent')
  assert.equal(failed.status, 'error')
  for (const record of [late, inconsistent, failed]) assert.deepEqual(record.outcomes, [])
})

test('edit scoring requires the original to pass and the change to reproduce', () => {
  const failed = { ...histogram, run: () => ({ ok: false }) }
  const results = [true, false, true]
  const flaky = { ...histogram, run: () => ({ ok: results.shift() }) }

  assert.equal(scoreEdit(failed, input, 'strict-rank'), 'original-failed')
  assert.equal(scoreEdit(flaky, input, 'strict-rank'), 'inconsistent')
  assert.throws(() => scoreEdit(histogram, input, 'unknown'), RangeError)
})
