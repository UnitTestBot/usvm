'use strict'

const assert = require('node:assert/strict')
const ts = require('../../fast-check-adapter/node_modules/typescript')
const { read } = require('../editor/fetch.cjs')
const { revision, sha256 } = require('../editor/sources.json')

// Two positive, separated replacements, with swapped lengths in the second.
// Define both grids before observing any result. Only the first selects a guard.
const discovery = { starts: [0, 1, 3], lengths: [1, 2, 3, 4], gaps: [1, 2] }
const validation = { starts: [5, 81], lengths: [5, 8, 13, 21], gaps: [3, 7] }
const fields = ['deleted', 'deletedBefore', 'deletedAfter', 'deletedAcross', 'hasRecovery']

function loadMap() {
  const source = read('upstream/subject.ts')
  const result = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    reportDiagnostics: true,
  })
  assert.deepEqual(result.diagnostics, [])

  const api = {}
  new Function('exports', result.outputText)(api)
  return api.StepMap
}

function* replacements({ starts, lengths, gaps }) {
  for (const start of starts) {
    for (const removed of lengths) {
      for (const inserted of lengths) {
        for (const gap of gaps) {
          yield [start, removed, inserted, start + removed + gap, inserted, removed]
        }
      }
    }
  }
}

function observe(StepMap, grid) {
  const rows = []
  let maps = 0
  for (const ranges of replacements(grid)) {
    const edit = new StepMap(ranges)
    const inverse = edit.invert()
    const last = ranges[3] + ranges[4]
    maps++

    for (let cursor = 0; cursor <= last + 1; cursor++) {
      for (const side of [-1, 1]) {
        const result = edit.mapResult(cursor, side)
        const mapped = edit.map(cursor, side)
        const back = inverse.map(mapped, side)
        assert.equal(result.pos, mapped)

        const { deleted, deletedBefore, deletedAfter, deletedAcross, recover } = result
        const flags = { deleted, deletedBefore, deletedAfter, deletedAcross, hasRecovery: recover !== null }
        const restored = recover === null ? back : inverse.recover(recover)
        assert.equal(restored, cursor)
        rows.push({ flags, success: back === cursor, example: { ranges, cursor, side, mapped, back, restored } })
      }
    }
  }

  const plainRoundTrips = rows.filter(row => row.success).length
  assert.ok(plainRoundTrips > 0 && plainRoundTrips < rows.length)
  return { rows, summary: { grid, maps, tested: rows.length, plainRoundTrips, withRecovery: rows.length } }
}

// The guard sees only flags of mapResult. Neither position nor the round-trip
// verdict is part of its vocabulary. hasRecovery uses the internal token's presence.
function* predicates() {
  const atoms = fields.flatMap(field => [
    { field, label: field, test: flags => flags[field] },
    { field, label: '!' + field, test: flags => !flags[field] },
  ])
  yield* atoms
  for (const [index, a] of atoms.entries()) {
    for (const b of atoms.slice(index + 1)) {
      if (a.field === b.field) continue
      const parts = [a, b]
      yield { parts, label: a.label + ' && ' + b.label, test: f => a.test(f) && b.test(f) }
      yield { parts, label: a.label + ' || ' + b.label, test: f => a.test(f) || b.test(f) }
    }
  }
}

function evaluate(guard, rows) {
  let accepted = 0
  let falsePositives = 0
  let falseNegatives = 0
  for (const { flags, success } of rows) {
    const predictsSuccess = guard.test(flags)
    if (predictsSuccess) accepted++
    if (predictsSuccess && !success) falsePositives++
    if (!predictsSuccess && success) falseNegatives++
  }
  return { guard: guard.label, accepted, falsePositives, falseNegatives }
}

function select(rows) {
  const counts = { proposed: 0, constant: 0, redundantOnGrid: 0, unsound: 0, sufficientOnly: 0, exact: 0 }
  const exact = []
  const alternatives = []
  // Enumeration is in increasing number of literals, then fixed vocabulary order.
  for (const guard of predicates()) {
    const result = evaluate(guard, rows)
    counts.proposed++
    if (result.accepted === 0 || result.accepted === rows.length) {
      counts.constant++
      continue
    }

    const redundant = guard.parts?.some(part => rows.every(({ flags }) => part.test(flags) === guard.test(flags)))
    if (redundant) {
      counts.redundantOnGrid++
      continue
    }
    if (result.falsePositives) counts.unsound++
    else if (result.falseNegatives) counts.sufficientOnly++
    else {
      counts.exact++
      exact.push(guard)
    }
    if (!guard.parts) alternatives.push(result)
  }
  assert.ok(exact.length > 0)
  return { chosen: exact[0], counts, alternatives, exact: exact.map(g => g.label) }
}

// For separated replacements of positive lengths, unchanged segments translate
// by an offset that the inverse cancels. Each endpoint maps to the corresponding
// endpoint. A strict interior point maps to an endpoint selected by side, and
// the inverse returns that original endpoint. Such points have deletedAcross.
// A zero-length insertion or deletion is outside this argument.
function discover() {
  const shared = discovery.lengths.some(length => validation.lengths.includes(length))
  assert.equal(shared, false)
  const StepMap = loadMap()
  const train = observe(StepMap, discovery)
  const { chosen, ...search } = select(train.rows)

  const heldOut = observe(StepMap, validation)
  const score = evaluate(chosen, heldOut.rows)
  assert.ok(score.accepted > 0 && score.accepted < heldOut.rows.length)
  assert.equal(score.falsePositives + score.falseNegatives, 0)

  const witness = ({ flags, example }) => ({ ...example, flags })
  return {
    revision, sha256: sha256['upstream/subject.ts'],
    hypothesis: 'edit.invert().map(edit.map(cursor, side), side) === cursor',
    scope: 'Two disjoint replacements of positive lengths (m,n) and (n,m) with a positive gap.',
    enumeration: 'Each ordered length pair, every cursor from 0 through the last endpoint plus one, both sides.',
    language: 'Signed flags and pairwise AND/OR. hasRecovery means mapResult.recover !== null (internal).',
    counterexample: witness(train.rows.find(row => !row.success)),
    deletedButRestored: witness(train.rows.find(row => row.success && row.flags.deleted)),
    discovery: train.summary, search, validation: { ...heldOut.summary, ...score },
  }
}

if (require.main === module) console.log(JSON.stringify(discover(), null, 2))

module.exports = { discover }
