'use strict'

// Post-study positive controls only. Explicitly encode domain knowledge to
// show the boundary of the claim about independent fast-check + Jazzer.
const assert = require('node:assert/strict')
const { fc, verify, executable } = require('./support.cjs')
const { domains } = require('./cases.cjs')
const { inDomains } = require('../admission.cjs')
const { resolve } = require('node:path')

function near(name) {
  const integer = (min, max) => fc.integer({ min, max })
  const jitter = integer(-1, 1)
  switch (name) {
    case 'events':
      return fc.tuple(integer(1, 3595), jitter, jitter)
        .map(([k, d1, d2]) => [30 * k, 48048 * k + d1, 1001 * k + d2])
    case 'control':
      return fc.tuple(integer(2, 3599999), jitter, jitter).map(([t, d1, d2]) => [t, t + d1, t + d2])
    case 'clips':
      return fc.tuple(integer(1, 3300), integer(1, 119), integer(1, 119), jitter, jitter)
        .map(([s, x, y, d1, d2]) => [s * 24, x * 24, (s + x) * 25 + d1, y * 25, (s + x + y) * 30 + d2])
    case 'shifts':
      return fc.tuple(integer(1, 78000000), integer(60000, 3600000), integer(60000, 3600000), jitter, jitter)
        .map(([s, x, y, d1, d2]) => [s, x, s + x + d1, y, s + x + y + d2])
    default: throw new Error(name)
  }
}

function explain(name, q) {
  if (name === 'events' || name === 'control') {
    const [x, y, z] = q
    const ticks = name === 'events' ? [8008 * x, 5 * y, 240 * z] : q
    const pairs = ticks.flatMap((t, i) => ticks.slice(i + 1).map(v => t === v))
    const projected = 3 - pairs.filter(Boolean).length
    const actual = new Set(ticks).size
    return { ticks, projected, actual }
  }

  const [a, x, b, y, c] = q
  const [u, v, w] = name === 'clips' ? [25, 24, 20] : [1, 1, 1]
  const input = [[a * u, (a + x) * u], [b * v, (b + y) * v], [c * w, (c + 1) * w]]
  const merged = []
  const simultaneous = []
  for (const [left, right] of input) {
    const prior = merged.at(-1)
    if (prior && prior[1] === left) prior[1] = right
    else merged.push([left, right])
  }
  for (let i = 0; i < input.length; i++) {
    const [left, right] = input[i]
    const next = input[i + 1]
    if (next && next[0] === right) {
      simultaneous.push([left, next[1]])
      i++
    } else simultaneous.push([left, right])
  }
  return { input, simultaneous, merged, projected: simultaneous.length, actual: merged.length }
}

function controls(root) {
  const { seeds, order } = require(resolve(root, 'plan.json'))
  return order.map(name => {
    const { run } = executable(name)
    const trials = seeds.map(seed => {
      const queries = fc.sample(near(name), { seed, numRuns: 100 })
      const holds = queries.map(q => {
        assert.ok(inDomains(q, domains[name]))
        const result = verify(name, run, q)
        const detail = explain(name, q)
        assert.equal(result, detail.projected === detail.actual)
        return result
      })
      return { seed, n: queries.length, failures: holds.filter(ok => !ok).length, first: holds.indexOf(false) + 1 }
    })
    const examples = new Map()
    for (const seed of seeds) {
      const report = require(resolve(root, String(seed), name, 'symbolic/result.json'))
      if (report.status !== 'found') continue
      const explanation = explain(name, report.witness)
      assert.notEqual(explanation.projected, explanation.actual)
      examples.set(report.witness.join(','), { input: report.witness, explanation })
    }
    return { name, trials, examples: [...examples.values()] }
  })
}

if (require.main === module) console.log(JSON.stringify(controls(process.argv[2]), null, 2))

module.exports = { near, explain, controls }
