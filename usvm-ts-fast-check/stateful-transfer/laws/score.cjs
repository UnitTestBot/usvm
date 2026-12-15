'use strict'

const assert = require('node:assert/strict')
const fs = require('node:fs')
const { join, resolve } = require('node:path')
const { isDeepStrictEqual } = require('node:util')
const { compile, load, engine, proposals } = require('./kit.cjs')
const { freeze } = require('./study.cjs')
const { convert, verifyCampaign } = require('../symbolic.cjs')
const { digest } = require('../snapshot.cjs')

const json = path => JSON.parse(fs.readFileSync(path))
const stable = value => JSON.parse(JSON.stringify(value))
const unique = values => [...new Set(values)].sort()
const minus = (left, right) => left.filter(id => !right.includes(id))

function sameRecords(dir, run, plan, spec) {
  const records = run.records.slice(plan.prefix)
  if (!run.campaign) {
    const controls = proposals(spec, run.seed, plan.count, run.arm)
    assert.deepEqual(records.map(r => r.query), controls.slice(0, records.length))
    return records.length === plan.count
  }

  const request = json(join(dir, 'request.json'))
  const campaign = json(join(dir, 'campaign.json'))
  assert.equal(request.sourceRoot, campaign.metadata.sourceRoot)
  request.sourceRoot = campaign.metadata.sourceRoot = join(dir, 'src')
  verifyCampaign(request, campaign)
  assert.equal(fs.readFileSync(join(dir, 'src/property.ts'), 'utf8'), spec[run.arm])
  assert.equal(request.configuration.seed, run.seed)
  assert.deepEqual(request.property.inputs.map(i => [i.domain.min, i.domain.max]), spec.domains)
  assert.equal(request.completedInputLimit, plan.count)
  assert.ok(request.symbolicTimeoutMillis <= plan.budget)
  const predicate = run.arm === 'short' ? 'relation' : 'full'
  assert.equal(request.property.id, run.name + '.' + predicate)
  const { candidates, ...details } = convert(campaign, null, predicate)
  const inputs = candidates.map(c => [c.query, c.prediction.expectedOutcome])
  assert.deepEqual(records.map(r => [r.query, r.prediction]), inputs)

  const { exitCode, confirmation, ...saved } = run.campaign
  assert.deepEqual(saved, stable(details))
  assert.equal(confirmation, campaign.result.confirmation?.status)
  const incomplete = saved.stop !== 'COMPLETED' || saved.omitted || saved.failedChecks || saved.unresolved ||
    saved.unresolvedHardQueries
  if (incomplete) return false
  return (saved.status === 'NO_VIOLATION_REACHED' && exitCode === 0) ||
    (saved.status === 'VIOLATION_REACHED' && exitCode === 1 && confirmation === 'CONFIRMED_PROPERTY_VIOLATION')
}

function observe(program, query) {
  try {
    return { ok: program(query).ok }
  } catch (error) {
    return { error: error.message }
  }
}

function scoreEdits(original, mutants, records) {
  const hits = []
  const exceptions = []
  for (const [id, mutant] of mutants) {
    for (const [i, record] of records.entries()) {
      if (record.status !== 'completed' || !record.ok) continue
      const first = observe(mutant, record.query)
      if (first.ok) continue
      if (first.error !== undefined) {
        exceptions.push({ id, i, error: first.error })
        continue
      }
      const second = observe(mutant, record.query)
      assert.deepEqual(second, first)
      assert.equal(original(record.query).ok, true)
      hits.push({ id, i, query: record.query })
      break
    }
  }
  return { hits, exceptions }
}

function score(folder) {
  const path = join(folder, 'plan.json')
  const { runtime, ...plan } = json(path)
  assert.equal(digest(fs.readFileSync(path)), json(join(folder, 'finish.json')).plan)
  assert.deepEqual(plan, freeze())
  const rows = []
  let rechecked = 0
  for (const fixture of plan.cases) {
    const name = fixture.name
    const spec = load(name)
    const replay = engine(spec)
    const original = compile(spec)
    const mutants = spec.edits.map(edit => [edit.id, compile(spec, { edit })])
    for (const [s, seed] of plan.seeds.entries()) {
      let common
      const block = []
      for (const arm of plan.arms) {
        const dir = join(folder, String(seed), name, arm)
        const run = json(join(dir, 'run.json'))
        assert.deepEqual([run.name, run.seed, run.arm], [name, seed, arm])
        const complete = sameRecords(dir, run, plan, spec)
        let previous = 0
        for (const { ms, ...record } of run.records) {
          assert.ok(ms >= previous && ms <= run.elapsed)
          previous = ms
          if (record.status === 'late') {
            assert.ok(ms >= plan.budget)
            assert.deepEqual(record.outcomes, [])
            continue
          }
          assert.ok(ms < plan.budget)
          assert.deepEqual(replay(record.query, arm, record.prediction), record)
          rechecked++
        }
        const head = run.records.slice(0, plan.prefix).map(({ ms, ...r }) => r)
        common ??= head
        assert.deepEqual(head.map(r => r.query), fixture.initial[s])
        assert.ok(isDeepStrictEqual(common, head))
        const start = unique(head.flatMap(r => r.outcomes))
        const tail = run.records.slice(plan.prefix)
        const done = tail.filter(r => r.status === 'completed')
        const outcomes = unique(start.concat(done.flatMap(r => r.outcomes)))
        const { hits, exceptions } = scoreEdits(original, mutants, run.records)
        const finished = complete && tail.length === done.length
        const row = {
          seed, name, arm, finished, ms: run.elapsed, status: run.campaign?.status ?? 'PBT',
          stop: run.campaign?.stop, unresolved: run.campaign?.unresolvedHardQueries,
          count: done.length, other: tail.length - done.length,
          distinct: new Set(done.map(r => r.query.join(','))).size,
          matched: done.filter(r => r.matched).length, originalFalse: done.filter(r => !r.ok).length,
          agreed: done.filter(r => r.agrees === true).length, disagreed: done.filter(r => r.agrees === false).length,
          start, outcomes, added: minus(outcomes, start), hits, exceptions,
          addedEdits: hits.filter(h => h.i >= plan.prefix).map(h => h.id),
        }
        block.push(row)
      }
      for (const row of block) {
        const pairs = {}
        for (const reference of block) {
          if (!row.finished || !reference.finished || row === reference || !row.count || !reference.count) continue
          pairs[reference.arm] = {
            gained: minus(row.outcomes, reference.outcomes), lost: minus(reference.outcomes, row.outcomes),
            editGains: minus(row.addedEdits, reference.addedEdits), editLosses: minus(reference.addedEdits, row.addedEdits),
          }
        }
        rows.push({ ...row, pairs })
      }
    }
  }
  return { rechecked, rows }
}

if (require.main === module) {
  const result = score(resolve(process.argv[2]))
  console.log(JSON.stringify(result, null, 2))
}

module.exports = { scoreEdits, score }
