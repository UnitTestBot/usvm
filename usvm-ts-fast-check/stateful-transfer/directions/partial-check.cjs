'use strict'

const fs = require('node:fs')
const { join, resolve } = require('node:path')
const assert = require('node:assert/strict')
const { prefix } = require('../contrast/support.cjs')
const { digest } = require('../snapshot.cjs')
const { load } = require('./native.cjs')
const { instrument } = require('./partial.cjs')

const root = resolve(process.argv[2])
const complete = load(join(root, 'measurements.json'))
const file = join(root, 'partial', 'plan.json')
const plan = load(file)
const finish = load(join(root, 'partial', 'finish.json'))
const base = fs.readFileSync(join(__dirname, 'concrete.cjs'), 'utf8')
assert.equal(digest(base), plan.base)
assert.equal(digest(instrument(base)), plan.instrumented)
assert.equal(digest(fs.readFileSync(join(__dirname, 'partial.cjs'))), plan.driver)
assert.equal(finish.plan, digest(fs.readFileSync(file)))
assert.deepEqual(finish.logs.map(({ name, seed, arm }) => ({ name, seed, arm })), plan.jobs)

function bits(set) {
  return set.toString(2).replace(/0/g, '').length
}
const union = rows => rows.reduce((x, y) => x | y.mask, 0)
const mode = { F: 'fresh', holds: 'first_USVM', seeded: 'extra_PBT' }
function read(name, seed, arm) {
  const path = join(root, 'partial', name, String(seed), arm, 'result.json')
  const record = load(path)
  const log = finish.logs.find(v => v.name === name && v.seed === seed && v.arm === arm)
  assert.equal(log.hash, digest(fs.readFileSync(path)))
  assert.deepEqual(log, load(join(root, 'partial', name, String(seed), arm, 'clock.json')))
  assert.equal(record.limit, 2000)

  const first = complete.runs.find(v => v.name === name && v.seed === seed && v.arm === 'S')
  const initial = prefix(name, seed, plan.prefix + 1)
  const extra = initial.pop()
  const expected = { F: [], seeded: [extra], holds: [first.rows[0].args] }
  assert.equal(first.rows[0].value, true)
  assert.equal(record.initial, digest(JSON.stringify(initial)))
  assert.deepEqual(record.donated, expected[arm])
  assert.ok(first.wall + log.wall <= complete.budget)
  return record.rows
}

const output = [['name', 'seed', 'arm', 'start', 'final', 'mutations', 'beyond_start', 'beyond_matched_union',
  'lost_vs_matched_union', 'patterns', 'false', 'add_vs_161_union', 'lost_vs_161_union',
  'standalone_F_outcomes_at_cost', 'charged_ms']]
for (const { name, seed, arm } of plan.jobs) {
  const rows = read(name, seed, arm)
  const start = union(rows.filter(r => r.phase === 'prefix' || r.phase === 'replay'))
  const fresh = read(name, seed, 'F')
  const baseline = start | union(fresh)
  const control = start | union(read(name, seed, 'seeded'))
  const byArm = label => complete.runs.find(r => r.name === name && r.seed === seed && r.arm === label)
  const spent = finish.logs.find(r => r.name === name && r.seed === seed && r.arm === arm)
  const cost = spent.wall + (arm === 'holds' ? byArm('S').wall : 0)
  const standalone = byArm('F').rows.filter(r => r.ms <= cost)
  const generated = union(rows.filter(r => r.phase === 'mutation'))
  output.push([name, seed, mode[arm], bits(start), bits(union(rows)), bits(generated), bits(generated & ~start),
    bits(union(rows) & ~baseline), bits(baseline & ~union(rows)), new Set(rows.map(r => r.mask)).size,
    Number(rows.some(r => !r.value)), bits(union(rows) & ~control), bits(control & ~union(rows)),
    bits(union(standalone)), cost])
}
console.log(output.map(row => row.join(',')).join('\n'))
