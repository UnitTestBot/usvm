'use strict'

const fs = require('node:fs')
const { join, resolve } = require('node:path')
const assert = require('node:assert/strict')
const { read } = require('./fetch.cjs')
const { domains } = require('./cases.cjs')
const { prefix, executable, digest, verify, encode, decode, fc, ts } = require('./support.cjs')
const { convert, verifyCampaign } = require('../symbolic.cjs')
const json = file => JSON.parse(fs.readFileSync(file))
const sha = file => digest(fs.readFileSync(file))
const stable = obj => JSON.parse(JSON.stringify(obj))

function auditSymbolic(folder, row, budget) {
  const { name, seed, result } = row
  const request = json(join(folder, 'request.json'))
  const campaign = json(join(folder, 'campaign.json'))
  assert.equal(request.sourceRoot, campaign.metadata.sourceRoot)
  request.sourceRoot = campaign.metadata.sourceRoot = join(folder, 'src')
  verifyCampaign(request, campaign)
  assert.equal(request.mode, 'SYMBOLIC_ONLY')
  assert.equal(request.configuration.seed, seed)
  assert.equal(request.solverType, 'YICES')
  assert.ok(request.symbolicTimeoutMillis < budget)
  assert.equal(request.solverTimeoutMillis, 250)
  assert.deepEqual(request.property.inputs.map(i => [i.domain.min, i.domain.max]), domains[name])
  assert.equal(fs.readFileSync(join(folder, 'src/property.ts'), 'utf8'), read(name + '.ts'))
  const { exitCode, confirmation, ...details } = result
  assert.deepEqual(stable(convert(campaign, null, 'full')), details)
  const { run } = executable(name)
  const replay = details.candidates.map(({ query, prediction }) => {
    const actual = verify(name, run, query)
    return { query, actual, agreed: actual === prediction.expected }
  })
  assert.deepEqual(row.replay, replay)
  assert.equal(row.calls, replay.length)
  if (row.status === 'found') {
    assert.ok(row.elapsed < budget)
    assert.equal(exitCode, 1)
    assert.equal(confirmation, 'CONFIRMED_PROPERTY_VIOLATION')
    const proof = campaign.result.confirmation
    assert.equal(proof.status, confirmation)
    assert.equal(proof.originalReplay.admission, 'ADMITTED')
    assert.equal(proof.originalReplay.outcome, 'FALSE')
    assert.ok(proof.originalReplay.targetMatched)
    const input = proof.candidate.inputs.map(cell => Buffer.from(cell.bits, 'hex').readDoubleBE())
    assert.deepEqual(input, row.witness)
    assert.equal(verify(name, run, input), false)
    assert.equal(details.status, 'VIOLATION_REACHED')
    assert.equal(details.stop, 'COMPLETED')
    for (const key of ['unresolvedHardQueries', 'unresolved', 'failedChecks', 'omitted']) {
      assert.equal(details[key], 0)
    }
    assert.ok(replay.every(r => r.agreed))
    assert.ok(replay.some(r => !r.actual))
  }
  return { predicted: row.calls, disagreed: replay.filter(r => !r.agreed).length }
}

// Re-run unmodified TS on every accepted record. Count individual coincidences
// separately from joint hits. This check needs neither the Jazzer addon nor USVM.
function auditBinary(file, row) {
  const { name, calls, status, witness } = row
  const { run } = executable(name)
  const bytes = fs.readFileSync(file)
  const limits = domains[name]
  const size = limits.length
  assert.equal(bytes.length, calls * size * 4)
  const coincidences = size === 5 ? [0, 0] : [0, 0, 0]
  const q = Array(size)
  let rejected = 0
  for (let i = 0; i < calls; i++) {
    for (let j = 0; j < size; j++) {
      const n = bytes.readUInt32LE(4 * (i * size + j))
      if (n < limits[j][0] || n > limits[j][1]) throw new Error('Outside domain')
      q[j] = n
    }
    let first, second, third
    if (size === 5) {
      const clips = name === 'clips'
      first = (q[0] + q[1]) * (clips ? 25 : 1) === q[2] * (clips ? 24 : 1)
      second = (q[2] + q[3]) * (clips ? 6 : 1) === q[4] * (clips ? 5 : 1)
    } else {
      const rates = name === 'events'
      first = q[0] * (rates ? 8008 : 1) === q[1] * (rates ? 5 : 1)
      second = q[1] === q[2] * (rates ? 48 : 1)
      third = q[0] * (rates ? 1001 : 1) === q[2] * (rates ? 30 : 1)
      if (third) coincidences[2]++
    }
    if (first) coincidences[0]++
    if (second) coincidences[1]++
    const holds = run(...q)
    if (holds !== !(first && second)) throw new Error('Mathematical oracle mismatch')
    if (!holds) {
      assert.equal(i, calls - 1)
      assert.deepEqual(q, witness)
      rejected++
    }
  }
  assert.equal(rejected, Number(status === 'found'))
  return { calls, sha256: digest(bytes), coincidences, rejected }
}

function auditJazzer(folder, row, plan, starting, raw) {
  const log = fs.readFileSync(join(folder, 'process.log'), 'utf8')
  const units = Number(log.match(/number_of_executed_units:\s+(\d+)/)[1])
  const added = Number(log.match(/new_units_added:\s+(\d+)/)[1])
  assert.ok(log.includes('INFO: Seed: ' + row.seed))
  assert.ok(!log.includes('ERROR:'))
  assert.ok(row.args.includes('-use_value_profile=1'))
  assert.ok(row.args.includes('-max_len=' + domains[row.name].length * 4))
  assert.equal(row.calls + Number(row.status === 'exhausted'), units)
  const { run } = executable(row.name)
  if (row.status === 'found') {
    assert.equal(verify(row.name, run, row.witness), false)
    assert.ok(row.elapsed < plan.budget)
  } else {
    assert.equal(row.status, 'exhausted')
    assert.ok(row.elapsed >= plan.budget)
    assert.ok(added > 0)
  }
  for (const i of row.selected) {
    const encoded = encode(starting[i])
    assert.deepEqual(decode(encoded, domains[row.name]), starting[i])
    assert.deepEqual(fs.readFileSync(join(folder, 'seeds', String(i))), encoded)
  }
  for (const [, q] of row.patterns) verify(row.name, run, q)
  const inputs = raw ? auditBinary(join(folder, 'inputs.bin'), row) : undefined
  return { units, added, inputs }
}

function audit(root, raw) {
  const plan = json(join(root, 'plan.json'))
  const finish = json(join(root, 'finish.json'))
  assert.equal(sha(join(root, 'plan.json')), finish.plan)
  assert.equal(plan.node, process.version)
  assert.equal(plan.fc, fc.__version)
  assert.equal(plan.ts, ts.version)
  assert.equal(finish.logs.length, plan.order.length * plan.seeds.length * 2)
  for (const [file, hash] of Object.entries(plan.files)) assert.equal(sha(join(__dirname, file)), hash)
  assert.deepEqual(json(join(root, '..', 'runtime.json')), plan.runtime)
  const rows = []
  for (const seed of plan.seeds) {
    for (const name of plan.order) {
      const start = prefix(name, seed, plan.prefix)
      const { run, sites } = executable(name)
      assert.equal(digest(read(name + '.ts')), plan.cases[name].hash)
      assert.deepEqual(domains[name], plan.cases[name].domains)
      const common = start.filter(q => !verify(name, run, q))
      const pair = { seed, name, prefixHits: common.length }
      for (const arm of ['symbolic', 'jazzer']) {
        const folder = join(root, String(seed), name, arm)
        const row = json(join(folder, 'result.json'))
        const item = finish.logs.find(l => l.seed === seed && l.name === name && l.arm === arm)
        assert.equal(item.code, 0)
        for (const field of ['seed', 'name', 'arm', 'status', 'elapsed', 'calls', 'witness']) {
          assert.deepEqual(item[field], row[field])
        }
        assert.equal(row.program, plan.cases[name].hash)
        assert.deepEqual(row.sites, sites)
        assert.equal(row.count, start.length)
        assert.equal(row.prefix, digest(JSON.stringify(start)))
        assert.equal(row.prefixHits, common.length)
        let extra = {}
        if (common.length) assert.equal(row.status, 'prefix')
        else if (arm === 'symbolic') extra = auditSymbolic(folder, row, plan.budget)
        else extra = auditJazzer(folder, row, plan, start, raw)
        pair[arm] = { status: row.status, ms: row.elapsed, witness: row.witness, calls: row.calls, ...extra }
      }
      rows.push(pair)
    }
  }
  return { plan: finish.plan, rows }
}

if (require.main === module) {
  const root = resolve(process.argv[2])
  const raw = process.argv.includes('--inputs')
  console.log(JSON.stringify(audit(root, raw), null, 2))
}

module.exports = { audit, auditBinary }
