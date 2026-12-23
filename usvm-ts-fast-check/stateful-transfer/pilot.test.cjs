'use strict'

const assert = require('node:assert/strict')
const fs = require('node:fs')
const { tmpdir } = require('node:os')
const { join } = require('node:path')
const test = require('node:test')
const { validateInput } = require('./admission.cjs')
const { protocol, draw, controls, settings, report } = require('./pilot.cjs')
const { replay } = require('./replay.cjs')
const { snapshot } = require('./snapshot.cjs')
const { compare, summarize } = require('./score.cjs')

for (const name of Object.keys(protocol.cases)) {
  test(name + ' draws reproducible setups and admissible control queries', () => {
    const subject = require('./' + name + '/subject.cjs')
    const { setup, queries } = draw(subject)
    const { observations } = subject.run(setup, queries[0], 'original')

    assert.deepEqual(draw(subject), { setup, queries })
    assert.equal(queries.length, protocol.prefixSize + protocol.proposalLimit)
    for (const arm of ['independent', 'boundaries', 'aware']) {
      const batch = controls(subject, arm, setup, queries, observations)
      assert.equal(batch.length, protocol.proposalLimit)
      for (const query of batch) validateInput(subject, { setup, query })
    }
  })
}

function pair() {
  const subject = require('./queue/subject.cjs')
  const { setup, queries } = draw(subject)
  const prefix = queries.slice(0, protocol.prefixSize)
  const identity = snapshot('queue')
  const fixture = { ...identity, setup, prefix, edits: [] }
  const records = prefix.map(query => ({ ...replay(subject, structuredClone({ setup, query })), elapsedMillis: 10 }))
  const engine = { stop: 'COMPLETED', status: 'UNSUPPORTED', omitted: 0 }
  const run = { arm: 'full', seed: protocol.seed, status: 'completed', identity, engine, records }
  return { fixture, run }
}

test('gains and losses use branch identities even when totals tie', () => {
  const common = 'TreeCore.ts:3:1:true'
  const yes = 'TreeCore.ts:5:4:true'
  const no = 'TreeCore.ts:5:4:false'

  const delta = compare([common, yes], [common, no])

  assert.deepEqual(delta, { gained: [yes], lost: [no] })
})

test('an unsupported arm still reports the prefix and gets no new coverage', () => {
  const { fixture, run } = pair()

  const row = summarize(protocol, fixture, run.arm, run)

  assert.equal(row.status, 'partial')
  assert.equal(row.count, protocol.prefixSize)
  assert.equal(row.postPrefixCount, 0)
  assert.ok(row.outcomes.length > 0)
  assert.deepEqual(row.addedOutcomes, [])
})

test('partial prefixes and mismatched inputs cannot be silently compared', () => {
  const { fixture, run } = pair()
  const partial = { ...run, records: run.records.slice(1) }

  const row = summarize(protocol, fixture, run.arm, partial)

  assert.equal(row.status, 'incomplete-prefix')
  assert.equal(row.count, 0)
  run.records[0].input.query[0]++
  assert.throws(() => summarize(protocol, fixture, run.arm, run), assert.AssertionError)
})

test('campaign exit 1 requires confirmation, while exit 2 remains incomplete', () => {
  const { fixture, run } = pair()
  const engine = { ...run.engine, status: 'VIOLATION_REACHED', exitCode: 1 }
  const result = () => summarize(protocol, fixture, run.arm, { ...run, engine })

  assert.equal(result().status, 'partial')
  engine.confirmation = 'CONFIRMED_PROPERTY_VIOLATION'
  assert.equal(result().status, 'completed')
  engine.exitCode = 2
  assert.equal(result().status, 'partial')
})

test('an unresolved hard query prevents comparison even if the engine reported a verdict', () => {
  const { fixture, run } = pair()
  const engine = { ...run.engine, status: 'NO_VIOLATION_REACHED', exitCode: 0, unresolvedHardQueries: 1 }

  const result = summarize(protocol, fixture, run.arm, { ...run, engine })

  assert.equal(result.status, 'partial')
})

test('the completion timestamp is checked again when scoring', () => {
  const { fixture, run } = pair()
  run.records.at(-1).elapsedMillis = protocol.budgetMillis

  assert.throws(() => summarize(protocol, fixture, run.arm, run), /Invalid completion time/)
})

test('separate seeds change the setup and both control streams without mutating the pilot', () => {
  const subject = require('./interval/subject.cjs')
  const a = settings(806001, 60000)
  const b = settings(806011, 60000)
  const sample = draw(subject, a)
  const next = draw(subject, b)

  assert.deepEqual(draw(subject), sample)
  assert.notDeepEqual(sample.setup, next.setup)
  assert.notDeepEqual(sample.queries, next.queries)
  const boundaries = plan => controls(subject, 'boundaries', sample.setup, sample.queries, [], plan)
  assert.notDeepEqual(boundaries(a), boundaries(b))
  assert.equal(protocol.budgetMillis, 18000)
})

test('reporting reads the saved protocol for fast-check records with a null prototype', t => {
  const folder = fs.mkdtempSync(join(tmpdir(), 'stateful-report-'))
  t.after(() => fs.rmSync(folder, { recursive: true }))
  const options = settings(806021, 60000)
  const subject = require('./histogram/subject.cjs')
  const { setup, queries } = draw(subject, options)
  assert.equal(Object.getPrototypeOf(setup), null)
  const prefix = queries.slice(0, options.prefixSize)
  const identity = snapshot('histogram')
  const fixture = { ...identity, setup, prefix, edits: subject.edits, arms: ['full'] }
  const records = prefix.map(query => ({ ...replay(subject, { setup, query }), elapsedMillis: 10 }))
  const run = { identity, arm: 'full', seed: options.seed, status: 'completed', records,
    engine: { status: 'UNSUPPORTED', exitCode: 2, stop: 'COMPLETED' } }
  fs.mkdirSync(join(folder, 'histogram', 'full'), { recursive: true })
  fs.writeFileSync(join(folder, 'protocol.json'), JSON.stringify({ ...options, cases: [fixture] }))
  fs.writeFileSync(join(folder, 'histogram', 'full', 'run.json'), JSON.stringify(run))

  report(folder)
  const [row] = JSON.parse(fs.readFileSync(join(folder, 'results.json')))

  assert.equal(row.status, 'partial')
  assert.equal(row.count, options.prefixSize)
  assert.equal(row.postPrefixCount, 0)
})
