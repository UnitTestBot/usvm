'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { compile, engine, load } = require('./kit.cjs')

// Seed 806101. Each event was reached by the short predicate. The control
// is the first shared input. Edit witnesses include inputs from other strategies.
const fixtures = {
  editor: {
    // Inside the second replacement after the first grew by 3072.
    event: [52352, 0, 1024, 4096, 3072, 4194304],
    control: [76619, 33, 3068, 2663, 1467, 1665766],
    coverage: { event: 12, control: 2 },
    witnesses: {
      'reuse-first-index': [52326, 32, 4096, 4096, 4096, 4194304],
      'forget-prior-delta': [52352, 0, 1024, 4096, 3072, 4194304],
      'lose-left-affinity': [0, 0, 4096, 4096, 4096, 0],
    },
  },
  queue: {
    // Both reminders tie with pending jobs.
    event: [0, 393216, 524288, 0, 655360, 131072],
    control: [599178, 547443, 300273, 27232, 863609, 216232],
    coverage: { event: 16, control: 15 },
    witnesses: {
      'sift-tolerance': [0, 1, 1, 0, 0, 1],
      'opposite-child': [599178, 547443, 300273, 27232, 863609, 216232],
      'sink-tolerance': [0, 0, 0, 0, 0, 1],
    },
  },
  interval: {
    // Both shifts and both interruptions meet at 524288.
    event: [0, 524288, 524288, 0, 524288, 524288],
    control: [-399569, -452302, 300412, -972445, -136391, 966232],
    coverage: { event: 66, control: 66 },
    witnesses: {
      'separate-touching-shifts': [-64, -63, 1, 192, -1000000, 1],
      'skip-one-unit-left-fragment': [-562489, -491896, 70593, -502951, -491895, 11055],
      'skip-one-unit-right-fragment': [-193, -192, 1, -193, 192, 1],
    },
  },
  histogram: {
    // Three streams share the same sum and retain duplicate samples.
    event: [512, 1024, 512, 1024, 512, 1024, 0],
    control: [27, 1010, 19, 615, 12, 728, 8385],
    coverage: { event: 38, control: 38 },
    witnesses: {
      'replace-on-merge': [512, 1024, 512, 1024, 512, 1024, 0],
      'subtract-one-per-value': [512, 512, 512, 512, 512, 1024, 0],
      'strict-scalar-rank': [34, 500, 325, 425, 756, 825, 2240],
    },
  },
}

for (const [name, { event, control, coverage, witnesses }] of Object.entries(fixtures)) {
  const spec = load(name)
  const replay = engine(spec)

  test(name + ': a short hit and a passing full law give different predictions', () => {
    const hit = replay(event, 'short', 'FALSE')
    const miss = replay(control, 'short', 'HOLDS')
    const full = replay(event, 'full', 'HOLDS')

    assert.deepEqual(hit, {
      query: event, prediction: 'FALSE', status: 'completed',
      ok: true, matched: true, agrees: true, outcomes: full.outcomes,
    })
    assert.deepEqual(full, { ...hit, prediction: 'HOLDS' })
    assert.equal(replay(event, 'full', 'FALSE').agrees, false)
    assert.equal(replay(event, 'short', 'UNKNOWN').agrees, null)
    assert.equal(miss.status, 'completed')
    assert.equal(miss.ok, true)
    assert.equal(miss.matched, false)
    assert.equal(miss.agrees, true)

    for (const key of ['event', 'control']) {
      const { outcomes } = key === 'event' ? hit : miss
      assert.equal(outcomes.length, coverage[key])
      assert.deepEqual(outcomes, [...new Set(outcomes)].sort())
      for (const id of outcomes) assert.match(id, /^upstream\/.+\.ts:\d+:\d+:(true|false)$/)
    }
    assert.deepEqual(replay(control, 'short', 'HOLDS'), miss)
  })

  test(name + ': malformed and out-of-domain inputs earn no coverage', () => {
    const invalid = [event.slice(1), [...event, 0], new Array(event.length)]
    for (const [i, [min, max]] of spec.domains.entries()) {
      for (const value of [min - 1, max + 1, min + 0.5, -0]) {
        const query = [...event]
        query[i] = value
        invalid.push(query)
      }
    }

    for (const query of invalid) {
      const result = replay(query, 'full', 'HOLDS')

      assert.deepEqual(result, { query, prediction: 'HOLDS', status: 'rejected', outcomes: [] })
    }
  })

  test(name + ': each declared edit makes the full law reproducibly false', () => {
    assert.deepEqual(spec.edits.map(edit => edit.id).sort(), Object.keys(witnesses).sort())
    for (const edit of spec.edits) {
      const query = witnesses[edit.id]
      const changed = compile(spec, { edit })

      const baseline = replay(query, 'full')
      const first = changed(query)
      const second = changed(query)

      assert.equal(baseline.ok, true, edit.id)
      assert.equal(first.ok, false, edit.id)
      assert.deepEqual(second, first, edit.id)
      assert.deepEqual(replay(query, 'full'), baseline, edit.id)
    }
  })
}
