'use strict'

const fs = require('node:fs')
const assert = require('node:assert/strict')
const { join, resolve } = require('node:path')
const { load, source } = require('./native.cjs')
const { decode } = require('./decode.cjs')
const { digest } = require('../snapshot.cjs')
const { inDomains } = require('../admission.cjs')
const { domains } = require('../contrast/cases.cjs')
const { prefix } = require('../contrast/support.cjs')
const { observer } = require('./outcomes.cjs')

const root = resolve(process.argv[2])
const onlyNative = process.argv.includes('--native')
const hash = file => digest(fs.readFileSync(file))
const readPlan = type => {
  const path = join(root, type, 'plan.json')
  const plan = load(path)
  const finish = load(join(root, type, 'finish.json'))
  assert.equal(finish.plan, hash(path))
  assert.deepEqual(finish.logs.map(({ name, seed, arm }) => ({ name, seed, arm })), plan.jobs)
  for (const [file, expected] of Object.entries(plan.code)) assert.equal(hash(join(__dirname, file)), expected)
  return { plan, logs: finish.logs }
}
const { plan, logs } = readPlan('native')
const programs = {}
for (const name of plan.names) {
  assert.deepEqual(plan.programs[name], source(name))
  assert.deepEqual(plan.domains[name], domains[name])
  programs[name] = observer(name)
}
const runs = []
const getArgs = ({ args }) => args
const audit = (name, row) => {
  const { args, value } = row
  assert.ok(inDomains(args, domains[name]))
  const hit = programs[name].evaluate(args)
  assert.equal(hit.value, value)
  return hit.mask
}
function native(log, variant) {
  const { name, seed, arm, wall, elapsed } = log
  const path = join(root, variant, name, String(seed), arm)
  const file = join(path, 'campaign.json')
  const { before, after, ...clock } = log
  assert.deepEqual(load(join(path, 'clock.json')), clock)
  const base = { name, seed, arm: variant === 'native' ? arm : variant, wall, busy: !!(before?.length || after?.length) }
  const req = load(join(path, 'request.json'))
  assert.equal(req.configuration.timeoutMillis, plan.budget)
  assert.equal(req.configuration.numRuns, plan.prefix)
  assert.equal(req.configuration.seed, seed)
  for (const { module, sha256 } of req.configuration.inputExportRequest.sources) {
    assert.equal(sha256, digest(plan.programs[name][module]))
    assert.equal(hash(join(path, 'src', module)), sha256)
  }

  if (log.hash === null) {
    assert.ok(!fs.existsSync(file))
    runs.push({ ...base, error: log.signal || 'no_output', rows: [] })
    return
  }
  assert.equal(hash(file), log.hash)
  const campaign = load(file)
  const result = campaign.result
  const { pbt, symbolic } = decode(campaign, clock)
  const initial = arm === 'S' ? [] : prefix(name, seed, plan.prefix)
  assert.deepEqual(pbt.map(getArgs), initial)
  assert.equal(result.confirmation.status, 'CONFIRMED_PROPERTY_VIOLATION')
  assert.equal(symbolic.filter(r => !r.value).length, 1)
  const official = result.confirmationFinishedAtMillis + wall - elapsed
  assert.ok(official <= plan.budget)
  const guide = result.symbolic.edgeGuidance
  if (arm === 'G') {
    assert.equal(req.skipKnownPbtInputs, false)
    assert.equal(req.statementCoverageFeedback, true)
    assert.equal(guide.prioritizeNativeReplay, false)
  } else assert.equal(guide, undefined)

  const rows = []
  const seen = new Set()
  for (const [phase, entries] of [['prefix', pbt], ['symbolic', symbolic]]) {
    for (const row of entries) {
      const mask = audit(name, row)
      if (phase === 'prefix' && seen.has(mask)) continue
      rows.push({ ...row, phase, mask })
      seen.add(mask)
    }
  }
  runs.push({ ...base, pbt: pbt.length, symbolic: symbolic.length, evidence: guide?.evidenceStatus,
    reroutes: guide?.selectionCounts.multiStateReroutes, official, rows })
}
for (const log of logs) native(log, 'native')
for (const job of runs.filter(r => r.error)) {
  for (const attempt of ['retry', 'recheck']) {
    const file = join(root, attempt, job.name, String(job.seed), job.arm, 'clock.json')
    if (fs.existsSync(file)) native(load(file), attempt)
  }
}
if (!onlyNative) {
  const second = readPlan('concrete')
  assert.equal(second.plan.native, hash(join(root, 'native/plan.json')))
  assert.equal(second.plan.jazzer, hash(join(root, 'jazzer.js-fuzzer-4.0.0.tgz')))
  for (const log of second.logs) {
    const { name, seed, arm } = log
    const dir = join(root, 'concrete', name, String(seed), arm)
    const file = join(dir, 'result.json')
    assert.deepEqual(load(join(dir, 'clock.json')), log)
    assert.equal(log.status, 0)
    assert.equal(hash(file), log.hash)
    const r = load(file)
    assert.deepEqual([r.name, r.seed, r.arm, r.limit], [name, seed, arm, second.plan.budgets[arm]])
    assert.equal(r.fc, second.plan.fc)
    assert.equal(r.ts, second.plan.ts)
    const initial = prefix(name, seed, plan.prefix)
    assert.equal(r.initial, digest(JSON.stringify(initial)))
    const s = runs.find(t => t.name === name && t.seed === seed && t.arm === 'S')
    const allowed = s.rows.filter(t => arm === 'seeded' || (arm === 'holds' && t.value))
    assert.deepEqual(r.donated, allowed.map(getArgs))
    const prior = new Set(initial.concat(r.donated).map(q => q.join(',')))
    const seen = new Set()
    for (const row of r.rows) {
      assert.equal(audit(name, row), row.mask)
      assert.ok(row.ms <= r.limit && row.call <= r.calls)
      const key = row.phase + '/' + row.mask
      assert.ok(!seen.has(key) && r.phases[row.phase][row.mask] > 0)
      seen.add(key)
      const novel = row.phase === 'mutation'
      if (novel || row.phase === 'copy') assert.equal(prior.has(row.args.join(',')), !novel)
    }
    const counts = Object.values(r.phases).flatMap(p => Object.values(p))
    assert.equal(seen.size, counts.length)
    assert.equal(counts.reduce((a, b) => a + b), r.calls)
    runs.push({ name, seed, arm, wall: log.wall, calls: r.calls, rows: r.rows })
  }
}
const total = Object.fromEntries(plan.names.map(n => [n, programs[n].total]))
console.log(JSON.stringify({ total, budget: plan.budget, checkpoints: plan.checkpoints, runs }, null, 2))
