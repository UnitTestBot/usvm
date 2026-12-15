'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { createRequire } = require('node:module')
const adapter = createRequire(require.resolve('../fast-check-adapter/package.json'))
const fc = adapter('fast-check')
const { validateInput } = require('./admission.cjs')
const queue = require('./queue/subject.cjs')
const interval = require('./interval/subject.cjs')
const histogram = require('./histogram/subject.cjs')

for (const [name, subject] of Object.entries({ queue, interval, histogram })) {
  test(name + ' accepts unmodified generator samples and inclusive query bounds', () => {
    const samples = fc.sample(subject.sample(fc), { seed: 806, numRuns: 64 })
    const { setup } = samples[0]

    for (const sample of samples) validateInput(subject, sample)
    for (const end of [0, 1]) {
      const query = subject.domains.map(bounds => bounds[end])
      validateInput(subject, { setup, query })
    }
  })

  test(name + ' rejects malformed input records and queries', () => {
    const [{ setup, query }] = fc.sample(subject.sample(fc), { seed: 806, numRuns: 1 })
    const queries = [null, Array(query.length), query.slice(1), [...query, 0]]
    for (const [i, [min, max]] of subject.domains.entries()) {
      for (const value of [min - 1, max + 1, -0, min + 0.5, String(min), NaN, Infinity]) {
        queries.push(query.with(i, value))
      }
    }

    for (const invalid of [null, {}, { query }, { setup }, { setup, query, extra: 1 }]) {
      assert.throws(() => validateInput(subject, invalid), RangeError)
    }
    for (const invalid of [null, undefined, {}, []]) {
      assert.throws(() => subject.validateSetup(invalid), RangeError)
    }
    for (const invalid of queries) {
      assert.throws(() => validateInput(subject, { setup, query: invalid }), RangeError)
    }
  })
}

test('queue rejects normalized dates and times outside the generator', () => {
  const date = [2037, 12, 28]
  const times = [[0, 0, 0], [23, 59, 59], [0, 0, 0], [23, 59, 59]]

  queue.validateSetup({ date, times })

  for (const invalid of [[1969, 1, 1], [2038, 1, 1], [1970, 13, 1], [1970, 1, 29], Array(3)]) {
    assert.throws(() => queue.validateSetup({ date: invalid, times }), RangeError)
  }
  for (const invalid of [times.slice(1), Array(4), times.with(0, [24, 0, 0]), times.with(3, [0, 0, 60])]) {
    assert.throws(() => queue.validateSetup({ date, times: invalid }), RangeError)
  }
})

test('interval requires 12 triples of increasing signed bounds and a data-pool index', () => {
  const setup = Array.from({ length: 12 }, () => [-2147483648, 2147483647, 3])

  interval.validateSetup(setup)

  for (const row of [null, Array(3), [1, 1, 0], [1, 0, 1], [1, 2, 4], [1, 2, 0, 1], [0, 2147483648, 0]]) {
    assert.throws(() => interval.validateSetup(setup.with(0, row)), RangeError)
  }
  assert.throws(() => interval.validateSetup(Array(12)), RangeError)
  assert.throws(() => interval.validateSetup(setup.slice(1)), RangeError)
})

test('histogram keeps the shorter author examples outside the experiment', () => {
  const setup = { lowest: 1000, values: Array(20).fill(0), subtracted: Array(40).fill(false) }
  const short = { ...setup, values: [1, 2, 3] }

  histogram.validateSetup(setup)
  histogram.validateSetup({ ...setup, lowest: 1, values: Array(40).fill(Number.MAX_SAFE_INTEGER) })
  const control = histogram.run(short, [0])

  assert.ok(control.ok)
  assert.throws(() => histogram.validateSetup(short), RangeError)
  assert.throws(() => histogram.validateSetup({ ...setup, lowest: 2 }), RangeError)
  for (const values of [Array(20), Array(19).fill(0), Array(41).fill(0), setup.values.with(0, -0),
    setup.values.with(0, Number.MAX_SAFE_INTEGER + 1)]) {
    assert.throws(() => histogram.validateSetup({ ...setup, values }), RangeError)
  }
  for (const subtracted of [Array(40), Array(39).fill(true), setup.subtracted.with(39, 0)]) {
    assert.throws(() => histogram.validateSetup({ ...setup, subtracted }), RangeError)
  }
})
