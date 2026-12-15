'use strict'

const assert = require('node:assert/strict')
const { createRequire } = require('node:module')
const { test } = require('node:test')
const adapter = createRequire(require.resolve('../../fast-check-adapter/package.json'))
const ts = adapter('typescript')
const fc = adapter('fast-check')
const subject = require('./subject.cjs')
const { read } = require('./fetch.cjs')
const history = require('./history.json')

function samples(numRuns) {
  return fc.sample(subject.sample(fc), { seed: 20261213, numRuns })
}

test('plain replay and instrumented replay agree after JSON round-trip', () => {
  const sites = new Set()
  function hit(id, value) {
    sites.add(id)
    return value
  }

  for (const { setup, query } of samples(80)) {
    const plain = subject.run(setup, query)
    const restored = JSON.parse(JSON.stringify(setup))
    const traced = subject.run(restored, query, 'original', hit)

    assert.ok(plain.ok)
    assert.deepStrictEqual(traced, plain)
  }
  assert.ok(sites.size > 0)
  assert.ok([...sites].every(id => !id.includes('ArrayIntervalCollection')))
})

test('reject out-of-domain queries and unknown edits', () => {
  const [{ setup, query }] = samples(1)

  for (const invalid of [[0, 2], [1, 2147483648], [3.1, 1], [1]]) {
    assert.throws(() => subject.run(setup, invalid), RangeError)
  }
  assert.throws(() => subject.run(setup, query, 'invalid'), /Unknown edit/)
})

test('the unchanged model oracle rejects each edit on at least one state-aware input', () => {
  const [{ setup, query }] = samples(1)
  const { observations } = subject.run(setup, query)
  const detected = new Set()

  for (let i = 0; i < observations.length; i++) {
    const next = subject.aware(setup, query, i, observations)
    assert.ok(subject.run(setup, next).ok)
    for (const variant of subject.edits) {
      if (!subject.run(setup, next, variant).ok) detected.add(variant)
    }
  }

  assert.deepStrictEqual(detected, new Set(subject.edits))
})

// Exercise the generated full symbolic client concretely. For the optional
// history check, keep the current oracle and substitute the old tree closure.
function concreteClient(setup, revision) {
  const cache = new Map()
  function compile(source) {
    const { outputText } = ts.transpileModule(source, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    })
    const exports = {}
    new Function('exports', 'require', outputText)(exports, load)
    return exports
  }

  function load(id) {
    const name = id.split('/').at(-1)
    if (name === 'sha256') return { sha256: () => assert.fail('unused dependency') }
    if (!cache.has(name)) {
      const prior = 'upstream/history/' + revision + '/src/' + name + '.ts'
      const source = Object.hasOwn(history.sha256, prior)
        ? read(prior, history.sha256)
        : read('upstream/src/' + name + '.ts')
      cache.set(name, compile(source))
    }
    return cache.get(name)
  }
  return compile(subject.full(setup)).property
}

test('full client and native model agree on independent and state-aware queries', () => {
  const [{ setup, query }] = samples(1)
  const property = concreteClient(setup)
  const { observations } = subject.run(setup, query)

  for (let i = 0; i < observations.length; i++) {
    const next = subject.aware(setup, query, i, observations)
    assert.equal(property(...next), subject.run(setup, next).ok)
  }
  assert.equal(property(...query), subject.run(setup, query).ok)
})

test('real historical ordering failure and upstream fix', {
  skip: !process.env.INTERVAL_HISTORY,
}, () => {
  const [, { setup, query }] = samples(2)
  const { observations } = subject.run(setup, query)
  const probe = subject.aware(setup, query, 30, observations)
  const before = concreteClient(setup, history.before)
  const after = concreteClient(setup, history.after)

  assert.deepStrictEqual(probe, [1, 1688966020])
  assert.throws(() => before(...probe), error =>
    error.message === 'toBe' && error.stack.includes('SearchByLengthStartingAtCommand.run'))
  assert.ok(after(...probe))
  assert.ok(subject.run(setup, probe).ok)
  assert.ok(!subject.run(setup, probe, 'unsorted-after-clip').ok)
})
