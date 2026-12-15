'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { generalize } = require('./generalize.cjs')

const report = generalize()

test('a replacement and a pure deletion can have indistinguishable result flags', () => {
  const { collision } = report.discovery
  const { examples } = collision

  assert.equal(collision.flags.deletedAcross, false)
  assert.equal(collision.flags.deleted, true)
  assert.equal(collision.recover, 0)
  assert.deepEqual(examples.map(e => e.ranges), [[0, 1, 0], [0, 1, 1]])
  assert.deepEqual(examples.map(e => e.success), [false, true])
  assert.deepEqual(report.flagsOnly.exact, [])
})

test('only three-literal formulas with the deletion feature fit the selection data exactly', () => {
  const { extended, flagsOnly, validation } = report

  assert.deepEqual(flagsOnly.counts.map(row => row.proposed), [10, 80, 640])
  assert.deepEqual(extended.counts.map(row => row.proposed), [12, 120, 1280])
  assert.deepEqual(extended.counts.map(row => row.exact), [0, 0, 4])
  assert.equal(extended.exact[0], validation.checked.guard)
  assert.ok(extended.exact.includes('(!deletedAcross && (!deleted || !collapsed))'))
  assert.equal(validation.checked.accepted, validation.successes)
  assert.equal(validation.checked.falsePositives + validation.checked.falseNegatives, 0)
})

test('counts match the number of lost interior offsets and endpoint affinities', () => {
  for (const panel of [report.discovery, report.validation]) {
    const { counts, widths, starts, gaps } = panel.grid
    const positive = widths.filter(length => length > 0)
    const pairs = widths.length ** 2 - 1
    const interiors = positive.reduce((sum, length) => sum + length - 1, 0) * widths.length
    let maps = 0
    let slotsPerPair = 0
    for (const count of counts) {
      const schedules = starts.length * pairs ** count * gaps.length ** (count - 1)
      maps += schedules
      slotsPerPair += schedules * count / pairs
    }

    // Each interior point loses two affinities. Each pure deletion also
    // loses one inward-facing affinity at each of its two endpoints.
    const endpointLoss = 2 * slotsPerPair * positive.length
    const totalLoss = 2 * slotsPerPair * interiors + endpointLoss
    assert.equal(panel.maps, maps)
    assert.equal(panel.prior.falsePositives, endpointLoss)
    assert.equal(panel.prior.falseNegatives, 0)
    assert.equal(panel.tested - panel.successes, totalLoss)
  }
})
