'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { compile, load } = require('./kit.cjs')
const { cursor, schedule } = require('./transfer.cjs')

test('the cursor guard predicts both an interior loss and a reversible endpoint', () => {
  const spec = { ...load('editor'), full: cursor }
  const guarded = compile(spec)
  const unconditional = compile({ ...spec, full: cursor.replace('if ((back === pos) !== expected)', 'if (back !== pos)') })
  const inputs = [[0, 0, 2, 3, 1, 1], [0, 0, 2, 3, 1, 2]]

  const predict = inputs.map(query => guarded(query).ok)
  const returns = inputs.map(query => unconditional(query).ok)

  assert.deepEqual(predict, [true, true])
  assert.deepEqual(returns, [false, true])
})

test('a unit shift from a recorded centre makes the interval identity distinguish each edit', () => {
  const spec = { ...load('interval'), full: schedule }
  const original = compile(spec)
  const n = 524288
  const neighbours = [[-1, 0, n, 0, 0, n], [-1, 0, n, 0, n, n], [0, 0, n, -1, n, n]]

  for (const [i, edit] of spec.edits.entries()) {
    const changed = compile(spec, { edit })
    const query = neighbours[i]
    const centre = query.map(x => Math.max(0, x))

    assert.equal(original(query).ok, true)
    assert.equal(changed(centre).ok, true)
    assert.equal(changed(query).ok, false)
  }
})
