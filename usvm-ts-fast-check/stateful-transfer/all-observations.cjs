'use strict'

// Post-hoc sensitivity check. Uses the fixed study protocol and generates new queries.
// Usage: node all-observations.cjs run|check <stateful-transfer> <study> <sensitivity>
const assert = require('node:assert/strict')
const fs = require('node:fs')
const { createRequire } = require('node:module')
const { execFileSync } = require('node:child_process')
const { join, resolve } = require('node:path')
const [mode, base, study, output, trial, client] = process.argv.slice(2)
const load = createRequire(resolve(base, 'pilot.cjs'))
const { snapshot, digest } = load('./snapshot.cjs')
const { draw } = load('./pilot.cjs')
const read = (...path) => JSON.parse(fs.readFileSync(join(...path)))
const save = (file, data) => fs.writeFileSync(file, JSON.stringify(data, null, 2) + '\n', { flag: 'wx' })
const fileHash = (...path) => digest(fs.readFileSync(join(...path)))
const plans = [806001, 806011, 806021].map(seed => read(study, String(seed), 'protocol.json'))

function extend(subject, rows) {
  // The projection reaches its goal at the first exact match with ANY observed row.
  // All original observations are checked again on every native replay.
  const width = rows[0].length
  assert.ok(rows.every(r => r.length === width && r.every(Number.isSafeInteger)))
  const query = subject.domains.map((_, i) => 'q' + i)
  const values = rows.flat().map((_, i) => 'v' + i)
  const params = query.concat(values).map(n => n + ': number').join(', ')
  const tests = rows.map((_, i) => {
    const args = query.concat(values.slice(i * width, (i + 1) * width))
    return '  if (one(' + args.join(', ') + ') === 0) return 0;'
  })
  const single = subject.projection.replace('function observe(', 'function one(')
  assert.notEqual(single, subject.projection)
  const projection = [single, 'export function observe(' + params + '): number {', ...tests, '  return 1;', '}'].join('\n')
  return {
    ...subject, projection,
    run(...args) {
      const result = subject.run(...args)
      return { ...result, observations: [...result.observations, result.observations.flat()] }
    },
  }
}

function replayAll(subject, input, options) {
  const { replay } = load('./replay.cjs')
  const record = replay(subject, input, options)
  if (record.concrete) record.concrete.observations.pop()
  return record
}

function generate(plan, name) {
  const start = performance.now()
  const deadline = start + plan.budgetMillis
  const { replay } = load('./replay.cjs')
  const subject = load('./' + name + '/subject.cjs')
  const { setup, queries } = draw(subject, plan)
  const records = []
  function keep(record) {
    const elapsedMillis = performance.now() - start
    if (elapsedMillis >= plan.budgetMillis && record.status === 'completed') {
      record.status = 'late'
      record.outcomes = []
    }
    records.push({ ...record, elapsedMillis })
  }
  for (const query of queries.slice(0, plan.prefixSize)) {
    keep(replay(subject, { setup, query }, { deadline }))
    assert.equal(records.at(-1).status, 'completed')
  }

  const rows = records[0].concrete.observations
  const observation = { index: rows.length, values: rows.flat() }
  const expanded = extend(subject, rows)
  const { runSymbolic } = load('./symbolic.cjs')
  const directory = resolve(output, String(plan.seed), name)
  const { candidates, ...engine } = runSymbolic({
    name, subject: expanded, setup, observation, directory, seed: plan.seed,
    proposalLimit: plan.proposalLimit, deadline, arm: 'short',
  })
  for (const { query, prediction } of candidates) {
    keep(replayAll(expanded, { setup, query }, { prediction, deadline }))
  }
  const elapsedMillis = performance.now() - start
  save(join(directory, 'run.json'), {
    identity: snapshot(name), arm: 'short', strategy: 'all-observations', seed: plan.seed, status: 'completed',
    elapsedMillis, engine, records,
  })
}

function protocol() {
  return {
    panel: 'post-hoc', strategy: 'all-observations', hash: fileHash(__filename),
    driver: fileHash(base, 'pilot.cjs'),
    inputs: plans.map(plan => ({
      seed: plan.seed, protocol: fileHash(study, String(plan.seed), 'protocol.json'),
      cases: plan.cases.map(c => snapshot(c.name)),
    })),
  }
}

function check(plan, fixture) {
  const { summarize, compare } = load('./score.cjs')
  const { verifyCampaign, convert } = load('./symbolic.cjs')
  const { replay } = load('./replay.cjs')
  const { name } = fixture
  const seed = String(plan.seed)
  const dir = join(output, seed, name)
  const run = read(dir, 'run.json')
  const first = read(study, seed, name, 'short', 'run.json')
  const subject = load('./' + name + '/subject.cjs')
  const head = r => r.records.slice(0, plan.prefixSize).map(({ elapsedMillis, ...record }) => record)
  assert.deepEqual(head(run), head(first))
  const rows = run.records[0].concrete.observations
  const observation = { index: rows.length, values: rows.flat() }
  const expanded = extend(subject, rows)
  const request = read(dir, 'request.json')
  const artifact = read(dir, 'campaign.json')
  assert.equal(request.sourceRoot, artifact.metadata.sourceRoot)
  request.sourceRoot = artifact.metadata.sourceRoot = resolve(dir, 'src')
  verifyCampaign(request, artifact)
  assert.equal(request.configuration.seed, plan.seed)
  assert.ok(fs.readFileSync(join(dir, 'src/property.ts'), 'utf8').startsWith(expanded.projection))
  const { candidates, ...details } = convert(artifact, observation)
  const { exitCode, confirmation, ...engine } = run.engine
  assert.deepEqual(engine, JSON.parse(JSON.stringify(details)))
  assert.equal(confirmation, artifact.result.confirmation?.status)
  assert.ok([0, 1, 2].includes(exitCode))
  const later = run.records.slice(plan.prefixSize)
  assert.deepEqual(later.map(r => ({ query: r.input.query, prediction: r.prediction })), candidates)
  for (const { elapsedMillis, ...record } of run.records) {
    if (record.status !== 'completed') continue
    const fresh = replay(subject, record.input)
    assert.deepEqual(fresh.concrete, record.concrete)
    assert.deepEqual(fresh.outcomes, record.outcomes)
    if (!record.prediction) continue
    const { input, prediction } = record
    assert.deepEqual(replayAll(expanded, input, { prediction }), record)
    const matched = rows.some((values, index) => {
      const individual = { observation: { index, values } }
      return replay(subject, input, { prediction: individual }).intermediate.status === 'matched'
    })
    assert.equal(record.intermediate.status, matched ? 'matched' : 'missed')
  }
  const result = summarize(plan, fixture, 'short', run)
  const differences = {}
  for (const row of read(study, seed, 'results.json')) {
    if (row.name !== name || row.status !== 'completed' || !row.postPrefixCount) continue
    if (result.status === 'completed' && result.postPrefixCount) differences[row.arm] = compare(result.outcomes, row.outcomes)
  }
  return { ...result, arm: 'all-observations', differences }
}

if (mode === 'one') {
  generate(plans.find(p => String(p.seed) === trial), client)
} else {
  const path = join(output, 'protocol.json')
  if (mode === 'run') {
    fs.mkdirSync(output)
    save(path, protocol())
    for (const plan of plans) {
      for (const { name } of plan.cases) {
        const seed = String(plan.seed)
        fs.mkdirSync(join(output, seed, name), { recursive: true })
        console.log(seed, name)
        execFileSync(process.execPath, [__filename, 'one', base, study, output, seed, name], { stdio: 'inherit' })
      }
    }
  } else assert.equal(mode, 'check')

  assert.deepEqual(read(path), protocol())
  const results = plans.flatMap(plan => plan.cases.map(fixture => check(plan, fixture)))
  const summary = join(output, 'results.json')
  if (mode === 'run') save(summary, results)
  else assert.deepEqual(read(summary), results)
  console.table(results.map(r => [r.seed, r.name, r.status, r.engine.status, r.postPrefixCount, r.matches,
    r.agreements, r.failedChecks, r.addedOutcomes.length, r.addedEdits.length]))
}
