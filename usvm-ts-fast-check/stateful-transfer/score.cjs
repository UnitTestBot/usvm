'use strict'

const assert = require('node:assert/strict')
const fs = require('node:fs')
const { join } = require('node:path')
const { snapshot } = require('./snapshot.cjs')
const { scoreEdit } = require('./replay.cjs')

function compare(outcomes, reference) {
  const actual = new Set(outcomes)
  const baseline = new Set(reference)
  return {
    gained: outcomes.filter(id => !baseline.has(id)),
    lost: reference.filter(id => !actual.has(id)),
  }
}

function summarize(plan, fixture, arm, run) {
  const { name, setup, prefix, edits } = fixture
  const row = {
    name, arm, seed: plan.seed, status: 'missing', count: 0, postPrefixCount: 0,
    outcomes: [], addedOutcomes: [], detected: [], addedEdits: [], checks: {},
  }
  if (!run) return row

  const { identity, engine, records, elapsedMillis } = run
  assert.equal(run.seed, plan.seed)
  assert.equal(run.arm, arm)
  assert.deepEqual(identity, snapshot(name))
  for (const [key, value] of Object.entries(identity)) assert.equal(value, fixture[key])

  const initial = records.slice(0, prefix.length)
  const complete = initial.length === prefix.length && initial.every(record => record.status === 'completed')
  if (!complete) return { ...row, status: 'incomplete-prefix', engine, elapsedMillis }
  assert.deepEqual(initial.map(record => record.input.query), prefix)

  const subject = require('./' + name + '/subject.cjs')
  assert.deepEqual(subject.edits, edits)
  const prefixOutcomes = new Set(initial.flatMap(record => record.outcomes))
  const outcomes = new Set()
  const detections = new Map()
  const inconsistent = new Set()
  let failedChecks = 0
  let disagreements = 0
  let agreements = 0
  let unknown = 0
  let matches = 0

  for (const [index, record] of records.entries()) {
    assert.deepEqual(record.input.setup, setup)
    row.checks[record.status] = (row.checks[record.status] ?? 0) + 1
    if (record.status !== 'completed') continue

    assert.ok(record.elapsedMillis >= 0 && record.elapsedMillis < plan.budgetMillis, 'Invalid completion time')
    if (record.predictionAgrees === false) disagreements++
    else if (record.predictionAgrees === true) agreements++
    else if (record.prediction) unknown++
    if (record.intermediate?.status === 'matched') matches++
    for (const outcome of record.outcomes) outcomes.add(outcome)
    row.count++

    if (!record.concrete.ok) {
      failedChecks++
      continue
    }
    for (const edit of edits) {
      if (detections.has(edit)) continue
      const verdict = scoreEdit(subject, record.input, edit)
      if (verdict === 'inconsistent' || verdict === 'original-failed') inconsistent.add(edit)
      if (verdict === 'detected') detections.set(edit, { edit, index })
    }
  }

  const symbolic = ['short', 'full', 'specialized'].includes(arm)
  const completeSearch = symbolic ? engine && completedCampaign(engine) : row.count === prefix.length + plan.proposalLimit
  const partial = !completeSearch || row.count !== records.length || inconsistent.size > 0
  const status = run.status === 'failed' ? 'failed' : partial ? 'partial' : 'completed'
  const covered = [...outcomes].sort()
  const detected = [...detections.values()]
  return {
    ...row, status, engine, elapsedMillis, matches, agreements, disagreements, unknown, failedChecks,
    postPrefixCount: row.count - prefix.length, prefixOutcomes: [...prefixOutcomes].sort(),
    outcomes: covered, addedOutcomes: covered.filter(id => !prefixOutcomes.has(id)),
    detected, addedEdits: detected.filter(hit => hit.index >= prefix.length),
    inconsistentEdits: [...inconsistent],
  }
}

function completedCampaign(engine) {
  const incomplete = engine.stop !== 'COMPLETED' || engine.processError || engine.unresolved ||
    engine.unresolvedHardQueries || engine.failedChecks || engine.omitted
  if (incomplete) return false
  if (engine.exitCode === 0) return engine.status === 'NO_VIOLATION_REACHED'

  return engine.exitCode === 1 && engine.status === 'VIOLATION_REACHED' &&
    engine.confirmation === 'CONFIRMED_PROPERTY_VIOLATION'
}

function score(directory, plan) {
  const rows = []
  for (const fixture of plan.cases) {
    let prefix
    const block = (fixture.arms ?? plan.arms).map(arm => {
      const file = join(directory, fixture.name, arm, 'run.json')
      const run = fs.existsSync(file) ? JSON.parse(fs.readFileSync(file)) : null
      const summary = summarize(plan, fixture, arm, run)
      if (summary.prefixOutcomes) {
        const initial = run.records.slice(0, plan.prefixSize).map(({ input, concrete, outcomes }) =>
          ({ input, concrete, outcomes }))
        prefix ??= initial
        assert.deepEqual(initial, prefix, 'Different initial executions for ' + fixture.name)
      }
      return summary
    })

    for (const row of block) {
      row.differences = {}
      for (const reference of block) {
        const comparable = row.status === 'completed' && reference.status === 'completed' &&
          row.postPrefixCount > 0 && reference.postPrefixCount > 0
        if (reference.arm === row.arm || !comparable) continue
        assert.deepEqual(row.prefixOutcomes, reference.prefixOutcomes)
        row.differences[reference.arm] = compare(row.outcomes, reference.outcomes)
      }
      rows.push(row)
    }
  }
  return rows
}

module.exports = { score, summarize, compare }
