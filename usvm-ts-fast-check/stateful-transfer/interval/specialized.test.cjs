'use strict'

const assert = require('node:assert/strict')
const { test } = require('node:test')
const { createRequire } = require('node:module')
const adapter = createRequire(require.resolve('../../fast-check-adapter/package.json'))
const ts = adapter('typescript')
const fc = adapter('fast-check')
const { read } = require('./fetch.cjs')
const subject = require('./subject.cjs')
const { specialized } = require('./specialized.cjs')

const small = [
  [0, 10, 3], [0, 10, 3], [0, 10, 1], [3, 5, 1],
  [0, 2, 0], [0, 10, 2], [1, 3, 3], [2, 4, 3],
  [0, 9, 2], [0, 9, 3], [1, 5, 0], [0, 1, 1],
]

function compile(source, load, inspect) {
  const { outputText, diagnostics } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    reportDiagnostics: true,
  })
  assert.deepEqual(diagnostics, [])

  const exports = {}
  new Function('exports', 'require', 'inspect', outputText)(exports, load, inspect)
  return exports
}

function client(source) {
  const modules = new Map()
  function load(id) {
    const name = id.split('/').at(-1)
    if (name === 'sha256') return { sha256: () => assert.fail('unexpected hash') }
    if (!modules.has(name)) modules.set(name, compile(read('upstream/src/' + name + '.ts'), load))
    return modules.get(name)
  }

  // The full client checks canonical strings. The specialized one compares the
  // three tuple fields directly. Restore the original serialization for the trace.
  const trace = []
  function inspect(value) {
    const canonical = Array.isArray(value) && Array.isArray(value[0])
    trace.push(canonical ? value.map(tuple => tuple.join(',')) : value)
  }
  const traced = source.replace('return new Matcher(actual)', 'inspect(actual); return new Matcher(actual)')
  const { property } = compile(traced, load, inspect)

  return query => {
    trace.length = 0
    const ok = property(...query)
    return { ok, trace: [...trace] }
  }
}

test('specialized and unmodified clients make the same checks on identical states', () => {
  const samples = fc.sample(subject.sample(fc), { seed: 806001, numRuns: 5 })
  samples.push({ setup: small, query: [3, 1] })

  for (const { setup, query } of samples) {
    const ordinary = client(subject.full(setup))
    const lowered = client(specialized(setup))
    const { observations } = subject.run(setup, query)
    const queries = [query, [1, -2147483648], [2147483647, 2147483647], [1, 0], [1, 1]]
    for (let i = 0; i < observations.length * 2; i++) {
      queries.push(subject.aware(setup, query, i, observations))
    }

    for (const candidate of queries) {
      const reference = ordinary(candidate)
      const result = lowered(candidate)

      assert.equal(result.ok, subject.run(setup, candidate).ok)
      assert.ok(result.trace.length > 30)
      assert.deepEqual(result, reference)
    }
  }
})

test('stable sort, copy, flatten and one-element splices preserve object identity', () => {
  const api = compile(specialized(small) +
    '\nexport { sortDense, copyDense, flatDense, removeAt, insertAt }')
  const a = { key: 2 }
  const b = { key: 2 }
  const c = { key: 1 }
  const original = [a, c, b, a]
  const compare = (x, y) => x.key - y.key

  const copy = api.copyDense(original)
  const sorted = api.sortDense(copy, compare)
  const flat = api.flatDense([[a, c], [], b, [a]])

  assert.notEqual(copy, original)
  assert.equal(sorted, copy)
  assert.deepEqual(original, [a, c, b, a])
  original.toSorted(compare).forEach((item, i) => assert.equal(sorted[i], item))
  original.forEach((item, i) => assert.equal(flat[i], item))

  for (let i = 0; i <= original.length; i++) {
    const items = [...original]
    const expected = [...original]
    expected.splice(i, 0, b)

    api.insertAt(items, i, b)
    expected.forEach((item, index) => assert.equal(items[index], item))

    api.removeAt(items, i)
    assert.equal(items.length, original.length)
    original.forEach((item, index) => assert.equal(items[index], item))
  }
})

test('all three tuple components and ordering remain observable to the checks', () => {
  const { Matcher, canon, Interval } = compile(specialized(small) + '\nexport { Matcher, canon }')
  const tuple = canon([new Interval(0, 1, 'a')])
  const matcher = new Matcher(tuple)

  matcher.toEqual([[0, 1, 'a']])
  for (const changed of [[-1, 1, 'a'], [0, 2, 'a'], [0, 1, 'b']]) {
    assert.throws(() => matcher.toEqual([changed]), /array entry/)
  }
  assert.throws(() => matcher.toEqual([]), /array length/)
  assert.throws(() => canon([new Interval(2, 4), new Interval(0, 3)]), /toBe/)
})
