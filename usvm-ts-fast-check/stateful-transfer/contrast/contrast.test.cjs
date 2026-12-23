'use strict'

const test = require('node:test')
const assert = require('node:assert/strict')
const { domains } = require('./cases.cjs')
const { encode, decode, executable, verify, fc, prefix } = require('./support.cjs')
const { explain, near } = require('./controls.cjs')
const { inDomains } = require('../admission.cjs')

for (const [name, limits] of Object.entries(domains)) {
  test(name + ': all prefix values can be supplied as raw integer coordinates', () => {
    const values = prefix(name, 806200, 1000)
    const short = Array.from({ length: limits.length * 4 + 1 }, (_, i) => Buffer.alloc(i, 255))

    for (const q of values) assert.deepEqual(decode(encode(q), limits), q)
    for (const bytes of short) assert.ok(inDomains(decode(bytes, limits), limits))
  })

  test(name + ': comparisons, direct execution and independent result agree', () => {
    const { run, sites } = executable(name)
    const observed = new Set()
    const traced = executable(name, (index, a, b, op) => {
      observed.add(index)
      return op === '===' ? a === b : a !== b
    }).run
    const biased = fc.sample(near(name), { seed: 806200, numRuns: 300 })
    const queries = prefix(name, 806200, 1000).concat(biased)
    const outcomes = new Set()

    for (const q of queries) {
      const actual = verify(name, run, q)
      const { projected, actual: oracle } = explain(name, q)

      assert.equal(actual, traced(...q))
      assert.equal(actual, projected === oracle)
      outcomes.add(actual)
    }

    assert.equal(observed.size, sites.length)
    assert.equal(outcomes.size, 2)
  })
}

test('common rate conversions admit exactly the expected positive coincidences', () => {
  const { run } = executable('events')

  for (let k = 1; k <= 3596; k++) {
    const q = [k * 30, k * 48048, k * 1001]

    assert.equal(verify('events', run, q), false)
    assert.equal(verify('events', run, [q[0], q[1] + 1, q[2]]), true)
  }
})

test('a match at only one of two seams never distinguishes the merge strategies', () => {
  const { run } = executable('clips')
  const adjacent = [0, 24, 25, 25, 60]

  assert.equal(verify('clips', run, adjacent), false)
  assert.equal(verify('clips', run, [0, 23, 25, 25, 60]), true)
  assert.equal(verify('clips', run, [0, 24, 25, 25, 61]), true)
})
