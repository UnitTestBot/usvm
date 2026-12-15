'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { discoverIdentities } = require('./identities.cjs')

const report = discoverIdentities()

test('single-interval observations select identities that transfer to mixed interval sets', () => {
  const { stats, laws, validation } = report
  const tested = validation.length ** 3

  assert.equal(stats.pairs, 22032)
  assert.ok(stats.isolated > stats.matched)
  assert.equal(stats.matched, 84)
  assert.equal(stats.distinctUpToRenaming, 16)
  assert.equal(new Set(laws.map(l => l.identity)).size, stats.distinctUpToRenaming)
  for (const law of laws) {
    assert.match(law.table, /^[01]{8}$/)
    assert.equal(law.tested, tested)
    assert.ok(law.empty > 0 && law.fragmented > 0)
  }
})

test('changing the observation and changing the operation exercise different edits', () => {
  const { baseline, followUp, replication } = report
  const detected = mode => mode.edits.map(edit => edit.detected.length)
  const counts = mode => mode.edits.map(edit => edit.detected[0]?.differences ?? 0)

  assert.deepEqual([baseline, ...followUp].map(detected), [
    [0, 15, 0], [7, 15, 0], [0, 14, 16], [7, 14, 16],
  ])
  assert.equal(replication.check.table, '01000101')
  assert.equal(replication.check.tested, 11 ** 3)
  assert.deepEqual(replication.results.map(counts), [
    [0, 158, 0], [87, 158, 0], [0, 160, 88], [87, 160, 88],
  ])
  for (const mode of [baseline, ...followUp, ...replication.results]) {
    assert.equal(mode.originalDifferences, 0)
  }
})

test('the adjacency edit can preserve the set but split its representation', () => {
  const [adjacency] = report.replication.results.at(-1).edits
  const { ranges, lhs, rhs } = adjacency.detected[0].sample

  assert.deepEqual(ranges, [[[10, 12]], [[10, 11]], [[10, 11]]])
  assert.deepEqual(lhs, [[10, 12]])
  assert.deepEqual(rhs, [[10, 11], [11, 12]])
})
