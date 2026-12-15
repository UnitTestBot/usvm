'use strict'

// Supplement the archived verifier, which replays only post-prefix symbolic proposals.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const { join, resolve } = require('node:path')
const { createRequire } = require('node:module')

const out = resolve(process.argv[2])
const load = createRequire(join(out, 'stateful-transfer/pilot.cjs'))
const { draw, controls } = load('./pilot.cjs')
const { replay } = load('./replay.cjs')
const { convert, verifyCampaign } = load('./symbolic.cjs')
const read = (...parts) => JSON.parse(fs.readFileSync(join(out, ...parts)))
const plan = read('pilot-04', 'protocol.json')
const pilot = { runs: 0, records: 0, repeated: 0, incomplete: {} }
const counter = {}

function campaign(folder, id) {
  const request = read(folder, 'request.json')
  const artifact = read(folder, 'campaign.json')
  assert.equal(request.mode, 'SYMBOLIC_ONLY')
  assert.equal(request.property.id, id)
  assert.equal(request.configuration.seed, plan.seed)
  assert.equal(request.completedInputLimit, plan.proposalLimit)
  assert.equal(request.solverType, 'YICES')
  assert.equal(request.solverTimeoutMillis, 250)
  assert.equal(request.configuration.timeoutMillis, request.symbolicTimeoutMillis)
  assert.ok(request.symbolicTimeoutMillis > 0 && request.symbolicTimeoutMillis <= plan.budgetMillis)
  assert.equal(artifact.result.symbolic?.edgeGuidance ?? null, null)
  verifyCampaign(request, artifact)
  return artifact
}

for (const { name, setup, prefix } of plan.cases) {
  const subject = load('./' + name + '/subject.cjs')
  const sample = draw(subject)
  assert.deepEqual(JSON.parse(JSON.stringify(sample.setup)), setup)
  assert.deepEqual(sample.queries.slice(0, plan.prefixSize), prefix)

  for (const arm of plan.arms) {
    const folder = join('pilot-04', name, arm)
    const run = read(folder, 'run.json')
    assert.equal(run.status, 'completed')
    pilot.runs++
    const symbolic = arm === 'full' || arm === 'short'
    if (symbolic) {
      campaign(folder, name + '.' + arm)
    } else {
      const observations = run.records[0].concrete.observations
      const stream = controls(subject, arm, setup, sample.queries, observations)
      const tail = run.records.slice(plan.prefixSize)
      assert.deepEqual(tail.map(r => r.input.query), stream.slice(0, tail.length))
    }

    for (const { elapsedMillis, ...record } of run.records) {
      pilot.records++
      if (record.status !== 'completed') {
        assert.deepEqual(record.outcomes, [])
        pilot.incomplete[record.status] = (pilot.incomplete[record.status] ?? 0) + 1
        continue
      }
      assert.ok(elapsedMillis < plan.budgetMillis)
      const fresh = replay(subject, record.input, { prediction: record.prediction })
      assert.deepEqual(JSON.parse(JSON.stringify(fresh)), record)
      pilot.repeated++
    }
  }
}

for (const arm of ['full', 'short']) {
  const folder = join('positive', arm)
  const artifact = campaign(folder, 'counter.' + arm)
  const { result, records } = read(folder, 'check.json')
  const observation = arm === 'short' ? { index: 0, values: [7] } : null
  const candidates = convert(artifact, observation).candidates
  assert.deepEqual(records.map(r => ({ query: r.input.query, prediction: r.prediction })), candidates)
  assert.equal(result.status, arm === 'short' ? 'VIOLATION_REACHED' : 'NO_VIOLATION_REACHED')
  for (const record of records) {
    const [q] = record.input.query
    assert.equal(record.status, 'completed')
    assert.equal(record.predictionAgrees, true)
    assert.equal(record.concrete.ok, true)
    assert.deepEqual(record.outcomes, ['property.ts:4:3:' + (q <= 7)])
    if (arm === 'short') assert.equal(record.intermediate.distance, q - 7)
  }
  const branches = new Set(records.flatMap(r => r.outcomes))
  const matches = records.filter(r => r.intermediate?.status === 'matched').length
  if (arm === 'full') assert.equal(branches.size, 2)
  if (arm === 'short') assert.ok(matches > 0)
  counter[arm] = { status: result.status, inputs: records.length, branches: branches.size, matches }
}

console.log(JSON.stringify({ pilot, counter }, null, 2))
