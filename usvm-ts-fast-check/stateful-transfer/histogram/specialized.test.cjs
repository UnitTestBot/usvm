'use strict'

const assert = require('node:assert/strict')
const { createRequire } = require('node:module')
const test = require('node:test')
const adapter = createRequire(require.resolve('../../fast-check-adapter/package.json'))
const ts = adapter('typescript')
const fc = adapter('fast-check')
const h = require('./subject.cjs')
const { specialized } = require('./specialized.cjs')

function client(setup) {
  const source = specialized(setup) + '\nexport { boundedScan, referenceScan }'
  const { outputText, diagnostics } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    reportDiagnostics: true,
  })
  assert.deepEqual(diagnostics, [])

  const api = {}
  new Function('exports', outputText)(api)
  return api
}

function percentile(index) {
  if (index === 0 || index === 10000) return index / 100
  const bits = Buffer.alloc(8)
  bits.writeDoubleBE(index / 100)
  bits.writeBigUInt64BE(bits.readBigUInt64BE() + 1n)
  return bits.readDoubleBE()
}

test('both residual scans preserve every rank for all query indices and possible totals', () => {
  // Values 1..40 use distinct unit-width buckets. Retaining 1..n makes the
  // selected value equal to its rank. The empty histogram returns zero.
  const values = Array.from({ length: 40 }, (_, i) => i + 1)
  const requests = Array.from({ length: 10001 }, (_, i) => percentile(i))
  for (let total = 0; total <= values.length; total++) {
    const setup = { lowest: 1, values, subtracted: values.map(value => value > total) }
    const { histogram } = h.specializationState(setup)
    const { boundedScan, referenceScan, property } = client(setup)

    for (const [q, p] of requests.entries()) {
      const actual = histogram.getValueAtPercentile(p)
      const expected = total === 0 ? 0 : Math.max(Math.ceil((p / 100) * total), 1)

      assert.equal(boundedScan(q), actual)
      assert.equal(referenceScan(q), expected)
      assert.equal(property(q), actual === expected)
    }
  }
})

test('the concrete property and specialization agree around boundaries after subtraction', () => {
  const values = Array.from({ length: 20 }, (_, i) => 512 * Math.floor(i / 3))
  const [{ setup: sampled }] = fc.sample(h.sample(fc), { seed: 806001, numRuns: 1 })
  const cases = [
    { lowest: 1, values, subtracted: Array(40).fill(true) },
    { lowest: 1000, values, subtracted: Array.from({ length: 40 }, (_, i) => i % 4 === 2) },
    sampled,
  ]

  for (const setup of cases) {
    const { property } = client(setup)
    const queries = new Set([0, 1, 9999, 10000])
    const { observations } = h.run(setup, [0])
    for (const [count, total] of observations) {
      const boundary = Math.round(10000 * count / total)
      for (const delta of [-1, 0, 1]) queries.add(Math.min(10000, boundary + delta))
    }

    for (const query of queries) {
      const original = h.run(setup, [query])

      assert.equal(property(query), original.ok, 'index ' + query)
    }
  }
})
