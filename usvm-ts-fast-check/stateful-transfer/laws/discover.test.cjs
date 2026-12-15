'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { discover } = require('./discover.cjs')

test('the smallest exact cursor guard separates both outcomes on a different grid', () => {
  const report = discover()
  const { search, discovery, validation } = report
  const { proposed, ...counts } = search.counts

  assert.equal(proposed, 90)
  assert.equal(Object.values(counts).reduce((sum, n) => sum + n), proposed)
  assert.deepEqual(search.exact, ['!deletedAcross', '!deletedBefore || !deletedAfter'])
  assert.equal(validation.guard, search.exact[0])
  for (const key of ['starts', 'lengths', 'gaps']) {
    assert.ok(validation.grid[key].every(value => !discovery.grid[key].includes(value)))
  }
  assert.equal(validation.falsePositives + validation.falseNegatives, 0)
  assert.equal(validation.accepted, validation.plainRoundTrips)
  assert.ok(validation.accepted > 0 && validation.accepted < validation.tested)
})

test('losing an interior offset and losing a token beside a cursor are distinct', () => {
  const { counterexample, deletedButRestored, search } = discover()
  const conservative = search.alternatives.find(candidate => candidate.guard === '!deleted')

  assert.equal(counterexample.flags.deletedAcross, true)
  assert.notEqual(counterexample.back, counterexample.cursor)
  assert.equal(counterexample.restored, counterexample.cursor)
  assert.equal(deletedButRestored.flags.deleted, true)
  assert.equal(deletedButRestored.flags.deletedAcross, false)
  assert.equal(deletedButRestored.back, deletedButRestored.cursor)
  assert.equal(conservative.falsePositives, 0)
  assert.ok(conservative.falseNegatives > 0)
})
