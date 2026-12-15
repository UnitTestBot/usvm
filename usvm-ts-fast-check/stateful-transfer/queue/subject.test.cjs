const assert = require('node:assert/strict')
const { readFileSync } = require('node:fs')
const { join } = require('node:path')
const test = require('node:test')
const fc = require('../../fast-check-adapter/node_modules/fast-check')
const ts = require('../../fast-check-adapter/node_modules/typescript')
const subject = require('./subject.cjs')

function load(source, imports = {}) {
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  })
  const exports = {}
  new Function('exports', 'require', outputText)(exports, name => imports[name])
  return exports
}

const library = load(readFileSync(join(__dirname, subject.files[0]), 'utf8'))
const { observe } = load(subject.projection)

test('upstream clear leaves an observable item in a one-element queue', () => {
  const queue = new library.default(1, (left, right) => left - right)
  queue.add(42)

  queue.clear()

  assert.equal(queue.size(), 0)
  assert.equal(queue.empty(), true)
  assert.equal(queue.peek(), null)
  assert.equal(queue.contains(41), false)
  assert.equal(queue.contains(42), true)
})

test('the full property separates dispatched, still queued and unseen deadlines after clear', () => {
  const setup = { date: [1970, 1, 1], times: [[1, 2, 3], [0, 0, 1], [1, 2, 3], [23, 59, 59]] }
  const { property } = load(subject.full(setup), { './upstream/src/index': library })
  const hit = (id, condition) => condition

  const controls = [
    [[0, 0, 0, 1], true],
    [[0, 1, 2, 3], false],
    [[0, 23, 59, 59], false],
    [[24836, 23, 59, 59], true],
  ]
  for (const [query, expected] of controls) {
    const traced = subject.run(setup, query, 'original', hit)
    const plain = subject.run(setup, query, 'original', null)

    assert.deepEqual(traced, plain)
    assert.deepEqual(plain.observations, [[3723], [1], [3723], [86399]])
    assert.equal(plain.ok, expected)
    assert.equal(property(...query), expected)
  }
})

test('full client agrees with the native array oracle across orderings, ties and UTC bounds', () => {
  const schedules = [
    [0, 1, 2, 3], [1, 0, 2, 3], [1, 2, 0, 3], [2, 1, 0, 0], [1, 1, 2, 0], [0, 0, 0, 0],
  ]
  const times = [[0, 0, 0], [0, 0, 1], [3, 4, 5], [23, 59, 59]]

  for (const date of [[1970, 1, 1], [2037, 12, 28]]) {
    for (const order of schedules) {
      const setup = { date, times: order.map(i => times[i]) }
      const { property } = load(subject.full(setup), { './upstream/src/index': library })
      const day = Date.UTC(date[0], date[1] - 1, date[2]) / 86400000

      for (const time of [...times, [1, 1, 1]]) {
        const query = [day, ...time]
        const expected = subject.run(setup, query, 'original')

        assert.equal(property(...query), expected.ok)
      }
    }
  }
})

test('symbolic minimum and first removal agree with native operations for every ordering of three jobs', () => {
  const setup = { date: [1970, 1, 1], times: Array(4).fill([0, 0, 0]) }
  const source = subject.full(setup) + '\nexport { minimum, removeEarliest }'
  const { minimum, removeEarliest } = load(source, { './upstream/src/index': library })
  const ranks = [0, 1, 86399]

  // All strict and weak orderings, including repeated minima.
  for (const a of ranks) {
    for (const b of ranks) {
      for (const c of ranks) {
        const jobs = [a, b, c]
        const native = jobs.slice()
        const expected = Math.min(...native)
        native.splice(native.indexOf(expected), 1)

        const first = minimum(jobs)
        removeEarliest(jobs, first)

        assert.equal(first, expected)
        assert.deepEqual(jobs, native)
        assert.equal(minimum(jobs), Math.min(...native))
      }
    }
  }
})

test('inverse queries stay in domain and agree with the projection, including duplicates', () => {
  fc.assert(fc.property(subject.sample(fc), ({ setup, query }) => {
    const { observations } = subject.run(setup, query, 'original', null)
    const remaining = observations.slice(0, 3).flat()
    remaining.splice(remaining.indexOf(Math.min(...remaining)), 1)
    remaining.push(observations[3][0])

    for (const [index, [key]] of observations.entries()) {
      const inverse = subject.aware(setup, query, index, observations)
      const result = subject.run(setup, inverse, 'original', null)

      assert.equal(inverse.length, subject.domains.length)
      subject.domains.forEach(([min, max], i) => assert.ok(inverse[i] >= min && inverse[i] <= max))
      assert.equal(observe(...inverse, key), 0)
      assert.equal(result.ok, !remaining.includes(key))
    }
  }), { seed: 806, numRuns: 100 })
})
