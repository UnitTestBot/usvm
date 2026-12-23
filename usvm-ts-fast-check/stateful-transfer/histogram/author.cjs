'use strict'

const { createRequire } = require('node:module')
const fc = createRequire(require.resolve('../../fast-check-adapter/package.json'))('fast-check')
const { originalInputs, runAtPercentile } = require('./subject.cjs')

for (const lowest of [1, 1000]) {
  const property = fc.property(originalInputs(fc), ([values, subtracted, p]) =>
    runAtPercentile({ values, subtracted, lowest }, p).ok)

  const result = fc.check(property, { seed: 19996, numRuns: 1000 })
  const { seed, numRuns, failed, counterexample } = result
  console.log(JSON.stringify({ lowest, seed, numRuns, failed, counterexample }))
}

const setup = { lowest: 1, values: [1, 2, 3], subtracted: [true, ...Array(39).fill(false)] }
for (const p of [50, 50.00000000000001]) {
  console.log(JSON.stringify({ p, ...runAtPercentile(setup, p) }))
}
