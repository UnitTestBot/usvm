'use strict'

// Post-hoc functional control. The generator is given the algebra of each example.
const { join, resolve } = require('node:path')
const assert = require('node:assert/strict')
const { near, explain } = require('../contrast/controls.cjs')
const { fc, executable, verify } = require('../contrast/support.cjs')
const { load } = require('./native.cjs')

const { seeds, names } = load(join(resolve(process.argv[2]), 'native', 'plan.json'))
const trials = []
for (const name of names) {
  const { run } = executable(name)
  for (const seed of seeds) {
    const args = fc.sample(near(name), { seed, numRuns: 100 })
    const hits = []
    for (const [i, input] of args.entries()) {
      const value = verify(name, run, input)
      const oracle = explain(name, input)
      assert.equal(value, oracle.projected === oracle.actual)
      if (!value) hits.push(i)
    }
    trials.push({ name, seed, first: hits.length ? hits[0] + 1 : null, total: hits.length, runs: args.length })
  }
}
console.log(JSON.stringify(trials, null, 2))
