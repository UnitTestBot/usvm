'use strict'

// The original extract.cjs requires one confirmed violation in every recorded
// campaign. A repeat may be inconclusive. Keep its actual, timely receipts.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const { join, resolve } = require('node:path')
const { digest } = require('../../snapshot.cjs')
const { inDomains } = require('../../admission.cjs')
const { domains } = require('../../contrast/cases.cjs')
const { prefix, fc, ts } = require('../../contrast/support.cjs')
const { source, load, mode } = require('../../directions/native.cjs')
const { observer } = require('../../directions/outcomes.cjs')
const { decode } = require('../../directions/decode.cjs')
const { instrument } = require('../../directions/partial.cjs')

const hash = path => digest(fs.readFileSync(path))
const code = file => join(__dirname, '../../directions', file)
const args = row => row.args

function inspect(root, onlyNative) {
  const plan = load(join(root, 'native/plan.json'))
  const original = load(join(root, 'rerun.json'))
  assert.equal(original.guidedDefault, 'HINT')
  assert.deepEqual([process.version, fc.__version, ts.version], [original.node, original.fc, original.ts])
  assert.deepEqual(plan.domains, domains)
  const programs = {}
  const total = {}
  for (const name of plan.names) {
    assert.deepEqual(plan.programs[name], source(name))
    programs[name] = observer(name)
    total[name] = programs[name].total
  }

  function evaluate(name, row) {
    assert.ok(inDomains(row.args, domains[name]))
    const hit = programs[name].evaluate(row.args)
    assert.equal(hit.value, row.value)
    return hit.mask
  }

  const runs = []
  const donors = new Map()
  for (const log of load(join(root, 'native/finish.json')).logs) {
    const { before, after, ...recorded } = log
    const { name, arm, seed, wall } = recorded
    const dir = join(root, 'native', name, String(seed), arm)
    const file = join(dir, 'campaign.json')
    const clock = load(join(dir, 'clock.json'))
    assert.deepEqual(clock, recorded)
    const row = { name, arm, seed, wall, busy: !!(before.length || after.length), rows: [] }
    runs.push(row)
    const request = load(join(dir, 'request.json'))
    assert.equal(request.mode, mode[arm])
    assert.equal(request.configuration.timeoutMillis, plan.budget)
    assert.equal(request.configuration.numRuns, plan.prefix)
    assert.equal(request.configuration.seed, seed)
    const sources = Object.entries(plan.programs[name]).map(([module, body]) => {
      const sha256 = digest(body)
      assert.equal(hash(join(dir, 'src', module)), sha256)
      return { module, sha256 }
    })
    assert.deepEqual(request.configuration.inputExportRequest.sources, sources)
    if (clock.hash === null) {
      assert.ok(!fs.existsSync(file))
      row.error = clock.signal || 'no_output'
      continue
    }

    assert.equal(hash(file), clock.hash)
    const campaign = load(file)
    const { result, configuration } = campaign
    assert.deepEqual(configuration.inputExportRequest.sources, request.configuration.inputExportRequest.sources)
    const { pbt, symbolic } = decode(campaign, clock)
    const initial = arm === 'S' ? [] : prefix(name, seed, plan.prefix)
    assert.deepEqual(pbt.map(args), initial.slice(0, pbt.length))
    if (arm === 'S') donors.set(name + seed, symbolic)
    const guide = result.symbolic?.edgeGuidance
    row.pbt = pbt.length
    row.symbolic = symbolic.length
    row.status = result.symbolic?.status
    row.stop = result.stop
    row.confirmation = result.confirmation?.status
    row.omitted = result.symbolic?.omittedCompletedInputs
    row.unresolved = result.symbolic?.solverStatistics?.unresolvedHardQueries
    if (arm === 'G' && guide) {
      const marker = guide.diagnostics.find(line => line.startsWith('Coverage selector: '))
      assert.match(marker, /^Coverage selector: (HINT|BFS|original) \(requested HINT, evidence /)
      assert.ok(marker.endsWith('evidence ' + guide.evidenceStatus + ')'))
      assert.equal(request.statementCoverageFeedback, true)
      assert.equal(request.skipKnownPbtInputs, false)
      assert.equal(guide.prioritizeNativeReplay, false)
      row.selector = marker
      row.evidence = guide.evidenceStatus
      row.selections = guide.selectionCounts
      row.reroutes = guide.selectionCounts?.multiStateReroutes
    } else {
      assert.equal(guide, undefined)
    }

    const seen = new Set()
    for (const [phase, entries] of [['prefix', pbt], ['symbolic', symbolic]]) {
      for (const entry of entries) {
        const mask = evaluate(name, entry)
        if (phase === 'prefix' && seen.has(mask)) continue
        row.rows.push({ ...entry, phase, mask })
        seen.add(mask)
      }
    }
    // Decode the confirmation itself. Reordering wall - elapsed + stamp can
    // round just below the very same replay time and lose a valid observation.
    const onlyConfirmation = { ...result, symbolicInputReplays: [], symbolicGoalReplays: [] }
    const official = decode({ ...campaign, result: onlyConfirmation }, clock).symbolic
    if (official.length) {
      assert.equal(official.length, 1)
      assert.equal(official[0].value, false)
      assert.ok(symbolic.some(entry => !entry.value && entry.ms <= official[0].ms))
      if (official[0].ms <= plan.budget) row.official = official[0].ms
    }

    const issues = []
    if (result.stop !== 'COMPLETED') issues.push(result.diagnostic || result.stop || 'incomplete')
    if (pbt.length !== initial.length) issues.push('incomplete prefix')
    if (row.omitted) issues.push('omitted inputs')
    if (row.unresolved) issues.push('unresolved queries')
    if (arm === 'G' && !row.selector?.startsWith('Coverage selector: HINT ')) issues.push('inactive HINT')
    if (issues.length) row.error = issues.join(', ')
  }

  const panel = { total, budget: plan.budget, checkpoints: plan.checkpoints, runs }
  if (onlyNative) return panel
  panel.partial = []
  for (const study of ['concrete', 'partial']) {
    const recipe = load(join(root, study, 'plan.json'))
    assert.equal(recipe.prefix, plan.prefix)
    if (study === 'concrete') {
      assert.equal(recipe.native, hash(join(root, 'native/plan.json')))
      assert.equal(recipe.jazzer, original.jazzer)
      assert.deepEqual(recipe.budgets, { P: plan.budget, F: plan.budget, holds: 2000, seeded: 2000 })
    } else {
      assert.deepEqual(recipe.budgets, { F: 2000, holds: 2000, seeded: 2000 })
      const base = fs.readFileSync(code('concrete.cjs'), 'utf8')
      assert.equal(recipe.base, digest(base))
      assert.equal(recipe.instrumented, digest(instrument(base)))
      assert.equal(recipe.driver, hash(code('partial.cjs')))
    }
    for (const log of load(join(root, study, 'finish.json')).logs) {
      const { name, arm, seed, wall } = log
      const dir = join(root, study, name, String(seed), arm)
      const row = { name, arm, seed, wall, rows: [] }
      const list = study === 'concrete' ? runs : panel.partial
      list.push(row)
      assert.deepEqual(load(join(dir, 'clock.json')), log)
      if (log.status !== 0 || log.hash === null) {
        row.error = log.signal || 'no_output'
        continue
      }
      const path = join(dir, 'result.json')
      assert.equal(log.hash, hash(path))
      const r = load(path)
      assert.deepEqual([r.name, r.seed, r.arm, r.limit], [name, seed, arm, recipe.budgets[arm]])
      assert.deepEqual([r.fc, r.ts], [original.fc, original.ts])
      const initial = prefix(name, seed, plan.prefix + 1)
      const extra = initial.pop()
      assert.equal(r.initial, digest(JSON.stringify(initial)))
      const donor = donors.get(name + seed) || []
      const gifts = study === 'partial'
        ? { holds: donor.slice(0, 1).map(args), seeded: [extra] }
        : { holds: donor.filter(e => e.value).map(args), seeded: donor.map(args) }
      assert.deepEqual(r.donated, gifts[arm] || [])
      const previous = new Set([...initial, ...r.donated].map(q => q.join(',')))
      const seen = new Set()
      for (const event of r.rows) {
        assert.equal(evaluate(name, event), event.mask)
        assert.ok(0 <= event.ms && event.ms < r.limit && event.call > 0 && event.call <= r.calls)
        const key = event.phase + '/' + event.mask
        assert.ok(!seen.has(key) && r.phases[event.phase][event.mask] > 0)
        seen.add(key)
        if (event.phase === 'mutation' || event.phase === 'copy') {
          assert.equal(previous.has(event.args.join(',')), event.phase === 'copy')
        }
      }
      const counts = Object.values(r.phases).flatMap(group => Object.values(group))
      assert.equal(seen.size, counts.length)
      assert.equal(counts.reduce((a, b) => a + b, 0), r.calls)
      Object.assign(row, { calls: r.calls, rows: r.rows, donated: r.donated.length })
    }
  }
  return panel
}

if (require.main === module) {
  const panel = inspect(resolve(process.argv[2]), process.argv.includes('--native'))
  console.log(JSON.stringify(panel, null, 2))
}
