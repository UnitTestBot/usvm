'use strict'

const assert = require('node:assert/strict')
const ts = require('../../fast-check-adapter/node_modules/typescript')
const { read } = require('../editor/fetch.cjs')
const { revision, sha256 } = require('../editor/sources.json')

// The selection grid has one or two edits. The fresh grid has three edits,
// different starts, different positive widths and different positive gaps.
const selection = { counts: [1, 2], starts: [0, 2], widths: [0, 1, 2, 3], gaps: [1, 2] }
const validation = { counts: [3], starts: [5, 9], widths: [0, 4, 7], gaps: [3, 5] }
const fields = ['deleted', 'deletedBefore', 'deletedAfter', 'deletedAcross', 'hasRecovery']

function loadMap() {
  const result = ts.transpileModule(read('upstream/subject.ts'), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    reportDiagnostics: true,
  })
  assert.deepEqual(result.diagnostics, [])
  const api = {}
  new Function('exports', result.outputText)(api)
  return api.StepMap
}

function* edits(grid, remaining, start, prior = []) {
  for (const removed of grid.widths) {
    for (const inserted of grid.widths) {
      if (removed === 0 && inserted === 0) continue
      const ranges = [...prior, start, removed, inserted]
      if (remaining === 1) yield ranges
      else {
        for (const gap of grid.gaps) {
          yield* edits(grid, remaining - 1, start + removed + gap, ranges)
        }
      }
    }
  }
}

function insideDeletion(ranges, cursor) {
  for (let i = 0; i < ranges.length; i += 3) {
    const start = ranges[i]
    const end = start + ranges[i + 1]
    if (ranges[i + 2] === 0 && start <= cursor && cursor <= end) return true
  }
  return false
}

function observe(StepMap, grid) {
  // Group by feature vector, retaining the multiplicities of both outcomes.
  const groups = new Map()
  const witnesses = new Map()
  let collision
  let maps = 0
  let tested = 0
  let successes = 0
  function visit(ranges) {
    const edit = new StepMap(ranges)
    const inverse = edit.invert()
    const end = ranges.at(-3) + ranges.at(-2)
    maps++
    for (let cursor = 0; cursor <= end + 1; cursor++) {
      const collapsed = insideDeletion(ranges, cursor)
      for (const side of [-1, 1]) {
        const result = edit.mapResult(cursor, side)
        const { deleted, deletedBefore, deletedAfter, deletedAcross, recover } = result
        const flags = { deleted, deletedBefore, deletedAfter, deletedAcross, hasRecovery: recover !== null }
        const signature = fields.map(key => Number(flags[key])).join('')
        const key = signature + Number(collapsed)
        const mapped = edit.map(cursor, side)
        const back = inverse.map(mapped, side)
        assert.equal(result.pos, mapped)
        const success = back === cursor
        tested++
        if (success) successes++

        if (!groups.has(key)) groups.set(key, { features: { ...flags, collapsed }, yes: 0, no: 0 })
        const group = groups.get(key)
        if (success) group.yes++
        else group.no++

        // Require the same side, cursor, mapped position and token as well as
        // the same flags. Even these extra observations cannot split the pair.
        if (!collision) {
          const id = JSON.stringify([signature, side, cursor, mapped, recover])
          const example = { ranges, collapsed, back, success }
          const first = witnesses.get(id)
          if (!first) witnesses.set(id, example)
          else if (first.success !== success) {
            collision = { flags, side, cursor, mapped, recover, examples: [first, example] }
          }
        }
      }
    }
  }

  for (const count of grid.counts) {
    for (const start of grid.starts) {
      for (const ranges of edits(grid, count, start)) visit(ranges)
    }
  }
  assert.ok(successes > 0 && successes < tested)
  return { groups: [...groups.values()], collision, summary: { grid, maps, tested, successes } }
}

function combine(a, b, op) {
  const test = op === '&&' ? f => a.test(f) && b.test(f) : f => a.test(f) || b.test(f)
  return { name: '(' + a.name + ' ' + op + ' ' + b.name + ')', size: a.size + b.size, test }
}

// All read-once formulas through three distinct variables, modulo commutativity
// and associativity. A mixed triple is specified by its outer literal and operator.
function* formulas(names) {
  const atoms = names.map(name => [
    { name, size: 1, test: f => f[name] },
    { name: '!' + name, size: 1, test: f => !f[name] },
  ])
  yield* atoms.flat()
  for (let i = 0; i < atoms.length; i++) {
    for (let j = i + 1; j < atoms.length; j++) {
      for (const a of atoms[i]) {
        for (const b of atoms[j]) {
          yield combine(a, b, '&&')
          yield combine(a, b, '||')
          for (const tail of atoms.slice(j + 1)) {
            for (const c of tail) {
              yield combine(a, combine(b, c, '&&'), '&&')
              yield combine(a, combine(b, c, '||'), '||')
              for (const [x, y, z] of [[a, b, c], [b, a, c], [c, a, b]]) {
                yield combine(x, combine(y, z, '||'), '&&')
                yield combine(x, combine(y, z, '&&'), '||')
              }
            }
          }
        }
      }
    }
  }
}

function score(guard, groups) {
  let accepted = 0
  let falsePositives = 0
  let falseNegatives = 0
  for (const { features, yes, no } of groups) {
    if (guard.test(features)) {
      accepted += yes + no
      falsePositives += no
    } else falseNegatives += yes
  }
  return { guard: guard.name, accepted, falsePositives, falseNegatives }
}

function search(names, data) {
  const counts = [1, 2, 3].map(size => ({ size, proposed: 0, constant: 0, exact: 0 }))
  const exact = []
  for (const guard of formulas(names)) {
    const tally = counts[guard.size - 1]
    tally.proposed++
    const result = score(guard, data.groups)
    if (result.accepted === 0 || result.accepted === data.summary.tested) tally.constant++
    else if (!result.falsePositives && !result.falseNegatives) {
      tally.exact++
      exact.push(guard)
    }
  }
  // Stable ties keep the declared field and formula enumeration order.
  exact.sort((a, b) => a.size - b.size)
  return { chosen: exact[0], report: { counts, exact: exact.map(g => g.name) } }
}

// Positive gaps isolate the edit containing the cursor. A plain insertion is
// reversible at its only original coordinate. Nonempty replacements lose the
// interior. Pure deletion also identifies both endpoints, so the inverse picks
// the original edge determined by affinity, losing the edge facing the deletion.
function generalize() {
  const StepMap = loadMap()
  const data = observe(StepMap, selection)
  const original = search(fields, data)
  const extended = search([...fields, 'collapsed'], data)
  assert.ok(data.collision && !original.chosen)
  assert.ok(extended.chosen)

  const prior = { name: '!deletedAcross', test: f => !f.deletedAcross }
  const fresh = observe(StepMap, validation)
  const checked = score(extended.chosen, fresh.groups)
  assert.ok(checked.accepted > 0 && checked.accepted < fresh.summary.tested)
  assert.equal(checked.falsePositives + checked.falseNegatives, 0)

  return {
    revision, sha256: sha256['upstream/subject.ts'],
    target: 'edit.invert().map(edit.map(cursor, side), side) === cursor',
    scope: 'Independent old/new widths except (0,0), positive gaps, both sides, every cursor from 0 through last end + 1.',
    fields, hasRecovery: 'mapResult.recover !== null (internal)',
    collapsed: 'The cursor lies in [start, start + removed] of a pure deletion in the original coordinates.',
    discovery: { ...data.summary, prior: score(prior, data.groups), collision: data.collision },
    flagsOnly: original.report, extended: extended.report,
    validation: { ...fresh.summary, prior: score(prior, fresh.groups), checked },
  }
}

if (require.main === module) console.log(JSON.stringify(generalize(), null, 2))

module.exports = { generalize }
