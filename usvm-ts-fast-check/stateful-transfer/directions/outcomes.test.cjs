'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { observer } = require('./outcomes.cjs')
const { inDomains } = require('../admission.cjs')
const { domains } = require('../contrast/cases.cjs')

const rows = {
  control: [[1, 2, 3], [1, 1, 2], [2, 1, 1], [1, 2, 1], [1, 1, 1]],
  events: [[1, 1, 1], [5, 8008, 1], [1, 48, 1], [30, 1, 1001], [30, 48048, 1001]],
  shifts: [[0, 60000, 0, 60000, 0], [0, 60000, 60000, 60000, 0],
    [0, 60000, 0, 60000, 60000], [0, 60000, 60000, 60000, 120000]],
  clips: [[0, 1, 0, 1, 0], [0, 24, 25, 1, 0], [0, 1, 0, 5, 6], [0, 24, 25, 5, 36]],
}

for (const [name, args] of Object.entries(rows)) {
  test(name + ' observes whole if conditions and preserves the skipped else-if', () => {
    const scope = observer(name)
    const expected = args.length === 5 ? [661, 598, 409, 421, 362] : [85, 98, 153, 162]
    assert.ok(args.every(q => inDomains(q, domains[name])))

    const results = args.map(scope.evaluate)
    const all = results.reduce((bits, r) => bits | r.mask, 0)

    assert.deepEqual(results.map(r => r.mask), expected)
    assert.equal(all, scope.full)
    assert.equal(scope.total, results.length)
    assert.deepEqual(results.map(r => r.value), args.map((_, i) => i !== args.length - 1))
  })
}
