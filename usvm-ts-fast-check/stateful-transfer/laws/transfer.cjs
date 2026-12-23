'use strict'

// Retrospective application of two selected properties to already logged inputs.
// This analysis cannot contribute to the timed scores or to the choice of inputs.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const { join } = require('node:path')
const { compile, load } = require('./kit.cjs')
const { scoreEdits } = require('./score.cjs')
const { inDomains } = require('../admission.cjs')

const read = file => JSON.parse(fs.readFileSync(file))

// On this series both replacements have positive lengths. The pure deletion
// feature of the generalized rule is therefore always false.
const cursor = `import { StepMap } from "./upstream/subject"

export function property(row: number, col: number, n: number, m: number, gap: number, pos: number): boolean {
  const start = row * 80 + col
  const edit = new StepMap([start, n, m, start + n + gap, m, n])
  for (const side of [-1, 1]) {
    const back = edit.invert().map(edit.map(pos, side), side)
    const expected = !edit.mapResult(pos, side).deletedAcross
    if ((back === pos) !== expected) return false
  }
  return true
}`

// A is the schedule, B a break, C an exception to the break. The right side
// uses chop instead of difference. Compare the actual merged representations.
const schedule = `import { IntervalTree } from "./upstream/src/IntervalTree"

function shifts(a: number, b: number, w: number): IntervalTree {
  return IntervalTree.fromTuples([[a, a + w], [b, b + w]])
}

export function property(a: number, b: number, w: number, c: number, d: number, h: number): boolean {
  const pause = IntervalTree.fromTuples([[c, c + h]])
  const exception = IntervalTree.fromTuples([[d, d + h]])
  const lhs = shifts(a, b, w).difference(pause.difference(exception)).clone()
  const reduced = shifts(a, b, w).clone()
  reduced.chop(c, c + h)
  const saved = shifts(a, b, w).intersection(IntervalTree.fromTuples([[d, d + h]]))
  const rhs = saved.rangeUnion(reduced).clone()

  lhs.mergeOverlaps()
  rhs.mergeOverlaps()
  const left = lhs.toArray()
  const right = rhs.toArray()
  if (left.length !== right.length) return false
  return left.every((it, i) => it.start === right[i].start && it.end === right[i].end)
}`

// Same number of centres as the interval short search, in generation order.
// A neighbour must be in-domain, new to this prefix and absent from all centres.
function nearby(spec, original, mutants, initial, centres) {
  const seen = new Set([...initial, ...centres].map(q => q.join(',')))
  const extra = []
  for (const centre of centres) {
    for (const [i, n] of centre.entries()) {
      for (const change of [-1, 1]) {
        const q = centre.slice()
        q[i] = n + change
        const key = q.join(',')
        const accept = inDomains(q, spec.domains) && !seen.has(key)
        if (!accept) continue
        seen.add(key)
        extra.push(q)
      }
    }
  }

  const inputs = [...initial, ...centres, ...extra]
  const observations = inputs.map(query => {
    const { ok } = original(query)
    assert.equal(ok, true)
    return { query, ok, status: 'completed' }
  })
  const { hits, exceptions } = scoreEdits(original, mutants, observations)
  assert.deepEqual(exceptions, [])
  const boundary = initial.length + centres.length
  const before = hits.filter(h => h.i < boundary).map(h => h.id)
  const added = hits.filter(h => h.i >= boundary).map(h => h.id)
  return { centres: centres.length, extra: extra.length, before, added, hits }
}

function evaluate(root) {
  const plan = read(join(root, 'plan.json'))
  const rows = []
  for (const [name, full] of Object.entries({ editor: cursor, interval: schedule })) {
    const spec = { ...load(name), full }
    const original = compile(spec)
    const mutants = spec.edits.map(edit => [edit.id, compile(spec, { edit })])
    const naive = name === 'editor'
      ? compile({ ...spec, full: cursor.replace('if ((back === pos) !== expected)', 'if (back !== pos)') })
      : null
    const example = plan.cases.find(c => c.name === name)

    for (const [i, seed] of plan.seeds.entries()) {
      for (const arm of plan.arms) {
        const run = read(join(root, String(seed), name, arm, 'run.json'))
        const records = run.records.filter(r => r.status === 'completed')
        assert.deepEqual(records.slice(0, plan.prefix).map(r => r.query), example.initial[i])
        const losses = []
        for (const [j, { query }] of records.entries()) {
          assert.ok(inDomains(query, spec.domains))
          assert.equal(original(query).ok, true)
          const lost = naive && !naive(query).ok
          if (lost) losses.push(j)
        }

        const replayed = records.map(({ query, status }) => ({ query, status, ok: true }))
        const { hits, exceptions } = scoreEdits(original, mutants, replayed)
        assert.deepEqual(exceptions, [])
        const prefix = hits.filter(h => h.i < plan.prefix).map(h => h.id)
        const additional = hits.filter(h => h.i >= plan.prefix).map(h => h.id)
        const naiveFailures = naive && {
          initial: losses.filter(j => j < plan.prefix).length,
          additional: losses.filter(j => j >= plan.prefix).length,
          example: losses.length ? records[losses[0]].query : null,
        }
        const around = name === 'interval' && arm !== 'full'
        const centres = records.slice(plan.prefix, plan.prefix + 7).map(r => r.query)
        const neighbours = around ? nearby(spec, original, mutants, example.initial[i], centres) : null
        rows.push({ name, seed, arm, tested: records.length, afterPrefix: records.length - plan.prefix,
          naiveFailures, prefix, additional, hits, neighbours })
      }
    }
  }
  const compared = rows.filter(row => row.neighbours)
  const common = Math.min(...compared.map(row => row.neighbours.extra))
  const equalCount = compared.map(({ seed, arm, neighbours, hits, afterPrefix }) => {
    const count = neighbours.centres + common
    const within = entries => entries.filter(h => h.i < plan.prefix + count).map(h => h.id)
    const direct = afterPrefix >= count ? within(hits) : null
    return { seed, arm, count, direct, nearby: within(neighbours.hits) }
  })
  return { scope: 'post hoc, outside the original deadline', rows, equalCount }
}

if (require.main === module) console.log(JSON.stringify(evaluate(process.argv[2]), null, 2))

module.exports = { cursor, schedule, evaluate }
