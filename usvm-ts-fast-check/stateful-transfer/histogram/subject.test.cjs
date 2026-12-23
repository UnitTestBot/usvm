'use strict'

const assert = require('node:assert/strict')
const { createRequire } = require('node:module')
const test = require('node:test')
const adapter = createRequire(require.resolve('../../fast-check-adapter/package.json'))
const ts = adapter('typescript')
const fc = adapter('fast-check')
const { read } = require('./fetch.cjs')
const h = require('./subject.cjs')
const { replay } = require('../replay.cjs')
const { specialized } = require('./specialized.cjs')

function compile(source, load) {
  const exports = {}
  const { outputText, diagnostics } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    reportDiagnostics: true,
  })
  assert.deepEqual(diagnostics, [])

  new Function('exports', 'require', outputText)(exports, load)
  return exports
}

function concreteClient(setup) {
  const modules = new Map()
  function load(id) {
    const file = id.startsWith('./upstream/') ? id.slice(2) + '.ts' : 'upstream/src/' + id.slice(2) + '.ts'
    assert.ok(h.files.includes(file))
    if (!modules.has(file)) modules.set(file, compile(read(file), load))
    return modules.get(file)
  }

  return compile(h.full(setup) + `
export { percentile, buildJs, iteratedRecordedValues, bruteForceRecordedValues, bruteForceValueAtPercentile }
`, load)
}

const two = {
  lowest: 1,
  values: [1, 2, 3],
  subtracted: [true, ...Array(39).fill(false)],
}

test('the full client advances every interior percentile by exactly one binary64 step', () => {
  const { percentile } = concreteClient(two)
  const bits = Buffer.alloc(8)

  assert.equal(percentile(0), 0)
  assert.equal(percentile(10000), 100)
  for (let index = 1; index < 10000; index++) {
    // Positive finite doubles increase in the same order as their unsigned bit patterns.
    bits.writeDoubleBE(index / 100)
    bits.writeBigUInt64BE(bits.readBigUInt64BE() + 1n)

    assert.equal(percentile(index), bits.readDoubleBE(), 'index ' + index)
  }
})

test('both specialized scans agree with the pinned methods on all queries for four fixed setups', () => {
  for (const seed of [806001, 806011, 806021, 806031]) {
    const [{ setup }] = fc.sample(h.sample(fc), { seed, numRuns: 1 })
    const full = concreteClient(setup)
    const residual = compile(specialized(setup) + '\nexport { boundedScan, referenceScan }')

    // Build the state independently of the specialization. Both percentile
    // methods are read-only, so the iterator comparison can bracket the sweep.
    const histogram = full.buildJs()
    const other = full.buildJs()
    for (const [i, value] of setup.values.entries()) {
      histogram.recordValue(value)
      if (setup.subtracted[i]) other.recordValue(value)
    }
    histogram.subtract(other)
    const buckets = full.bruteForceRecordedValues(histogram)
    assert.deepEqual(full.iteratedRecordedValues(histogram), buckets)

    const fresh = new Set([0, 1, 9999, 10000])
    for (let q = 0; q <= 10000; q++) {
      const p = full.percentile(q)
      const actual = histogram.getValueAtPercentile(p)
      const expected = full.bruteForceValueAtPercentile(histogram, p)
      const agrees = Object.is(actual, expected)
      if (!agrees) fresh.add(q)

      assert.equal(residual.boundedScan(q), actual)
      assert.equal(residual.referenceScan(q), expected)
      assert.equal(residual.property(q), agrees)
    }

    assert.deepEqual(full.iteratedRecordedValues(histogram), buckets)
    for (const q of fresh) assert.equal(residual.property(q), h.run(setup, [q]).ok)
  }
})

test('the unmodified implementation and upstream reference disagree one ULP above the median', () => {
  const { property: check } = concreteClient(two)

  const boundary = h.runAtPercentile(two, 50)
  const above = h.runAtPercentile(two, 50.00000000000001)

  assert.equal(boundary.ok, true)
  assert.equal(above.ok, false)
  assert.deepEqual(above.observations, [[1, 2], [2, 2]])
  assert.match(above.failure, /"actual":2,"expected":3/)
  assert.deepEqual(h.run(two, [5000]), above)
  assert.equal(check(5000), false)
  assert.equal(check(5001), true)
})

test('instrumented, uninstrumented and generated full clients agree on long inputs', () => {
  const corpus = fc.sample(h.sample(fc), { seed: 4834, numRuns: 5 })
  const ids = new Set()
  const hit = (id, condition) => {
    ids.add(id)
    return condition
  }

  for (const { setup, query } of corpus) {
    const traced = h.run(setup, query, 'original', hit)
    const plain = h.run(setup, query)
    const { property: full } = concreteClient(setup)

    assert.ok(setup.values.length >= 20 && setup.values.length <= 40)
    assert.deepEqual(traced, plain)
    assert.equal(full(...query), plain.ok)
    assert.equal(plain.observations.at(-1)?.[0] ?? 0, setup.values.filter((_, i) => !setup.subtracted[i]).length)
  }

  assert.ok([...ids].some(id => id.startsWith('src/JsHistogram.ts:')))
  assert.ok([...ids].every(id => !id.includes('spec')))
})

test('replay preserves both directions of repeated conditions in the original scan', () => {
  const [input] = fc.sample(h.sample(fc), { seed: 806001, numRuns: 1 })
  const outcomes = new Set()
  const original = h.run(input.setup, input.query, 'original', (id, value) => {
    outcomes.add(id + ':' + Boolean(value))
    return value
  })

  const record = replay(h, input)

  assert.equal(record.status, 'completed')
  assert.deepEqual(record.concrete, original)
  assert.deepEqual(record.outcomes, [...outcomes].sort())
  assert.ok(record.outcomes.some(key => key.endsWith(':true') && outcomes.has(key.replace(/true$/, 'false'))))
})

test('the projection and state-aware control use only cumulative counts after subtraction', () => {
  const { observe } = compile(h.projection)
  const input = [32]
  const { observations } = h.run(two, input)

  const query = h.aware(two, input, 0, observations)
  const empty = h.run({ ...two, subtracted: Array(40).fill(true) }, input)

  assert.equal(observe(...query, ...observations[0]), 0)
  assert.deepEqual(empty, { ok: true, observations: [] })
  assert.deepEqual(h.aware(two, input, 0, empty.observations), input)
})

test('two boundary edits affect valid inputs without changing subsequent original runs', () => {
  const original = h.run(two, [10000])
  const checks = h.edits.map(variant => h.run(two, [10000], variant))

  assert.equal(original.ok, true)
  assert.equal(checks.length, 2)
  assert.ok(checks.every(result => !result.ok))
  assert.deepEqual(h.run(two, [10000]), original)
})

test('upstream arbitraries retain small arrays and arbitrary doubles', () => {
  const batch = fc.sample(h.originalInputs(fc), { seed: 984, numRuns: 32 })

  assert.ok(batch.some(([values]) => values.length < 20))
  assert.ok(batch.some(([, , p]) => p > 0 && p < 100))
  for (const [values, subtracted, p] of batch) {
    assert.equal(subtracted.length, 40)
    assert.equal(typeof h.runAtPercentile({ values, subtracted, lowest: 1 }, p).ok, 'boolean')
  }
})

test('reject invalid setups, queries and edit names', () => {
  assert.throws(() => h.run({ ...two, subtracted: Array(40) }, [0]), /Invalid histogram/)
  assert.throws(() => h.run({ ...two, values: [-2] }, [0]), /Invalid histogram/)
  assert.throws(() => h.run(two, [2500, 0]), /Invalid percentile/)
  assert.throws(() => h.run(two, [10001]), /Invalid percentile/)
  assert.throws(() => h.run(two, [5.5]), /Invalid percentile/)
  assert.throws(() => h.run(two, [0], 'absent'), /Unknown edit/)
})
