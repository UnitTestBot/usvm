'use strict'

// Audit every timely input against the concrete program and its equality oracle.
// The final confirmation is timed independently of the first valid native false.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const { join, resolve } = require('node:path')
const { digest } = require('../../snapshot.cjs')
const { inDomains } = require('../../admission.cjs')
const { domains } = require('../../contrast/cases.cjs')
const { prefix, fc, ts } = require('../../contrast/support.cjs')
const { source, load } = require('../../directions/native.cjs')
const { observer } = require('../../directions/outcomes.cjs')
const { decode } = require('../../directions/decode.cjs')

const hash = path => digest(fs.readFileSync(path))

function inspect(root) {
  const plan = load(join(root, 'plan.json'))
  // The first, priority-only plan predates the optional second configuration.
  const prioritize = plan.prioritize ?? true
  assert.equal(typeof prioritize, 'boolean')
  const finish = load(join(root, 'finish.json'))
  assert.equal(finish.plan, hash(join(root, 'plan.json')))
  assert.deepEqual(finish.logs.map(({ name, seed, policy }) => ({ name, seed, policy })), plan.jobs)
  assert.deepEqual([process.version, fc.__version, ts.version], [plan.node, plan.fc, plan.ts])
  assert.deepEqual([plan.budget, plan.prefix], [15000, 160])
  for (const [name, expected] of Object.entries(plan.runtime.engine)) assert.equal(hash(join(root, 'engine', name)), expected)
  for (const [file, expected] of Object.entries(plan.code)) assert.equal(hash(join(__dirname, '../../directions', file)), expected)
  const programs = {}
  for (const name of Object.keys(plan.programs)) {
    assert.deepEqual(plan.programs[name], source(name))
    programs[name] = observer(name)
  }

  function audit(log) {
    const { name, seed, policy, wall, elapsed } = log
    const dir = join(root, name, String(seed), policy)
    const file = join(dir, 'campaign.json')
    const req = load(join(dir, 'request.json'))
    const { sourceRoot, nodeExecutable, externalDeadlineEpochMillis, ...template } = req
    assert.deepEqual(log, load(join(dir, 'clock.json')))
    assert.equal(hash(join(dir, 'request.json')), log.request)
    assert.equal(log.selector, '-Dusvm.pbt.selector=' + policy)
    assert.equal(log.arm, 'G')
    assert.equal(req.mode, 'COVERAGE_FEEDBACK')
    assert.equal(req.prioritizeNativeReplay, prioritize)
    assert.equal(req.skipKnownPbtInputs, prioritize)
    assert.equal(req.statementCoverageFeedback, true)
    assert.equal(externalDeadlineEpochMillis, log.epoch + plan.budget - 150)
    assert.equal(req.configuration.seed, seed)
    assert.equal(req.configuration.numRuns, plan.prefix)
    assert.equal(req.configuration.timeoutMillis, plan.budget)
    delete template.configuration.seed
    assert.deepEqual(template, plan.templates[name])
    const sources = Object.entries(plan.programs[name]).map(([module, body]) => {
      const sha256 = digest(body)
      assert.equal(hash(join(dir, 'src', module)), sha256)
      return { module, sha256 }
    })
    assert.deepEqual(req.configuration.inputExportRequest.sources, sources)

    const program = programs[name]
    const row = { name, seed, policy, wall, elapsed, exit: log.code, watchdog: log.watchdog,
      busy: !!(log.before.length || log.after.length), nodeExecutable, branches: program.total * 2, rows: [] }
    if (!log.hash) {
      assert.ok(!fs.existsSync(file))
      row.error = log.watchdog ? 'watchdog' : 'no output'
      return row
    }
    assert.equal(hash(file), log.hash)
    if (log.artifactError) {
      row.error = 'invalid output: ' + log.artifactError
      return row
    }

    const campaign = load(file)
    const { result, metadata, configuration } = campaign
    assert.equal(metadata.sourceRoot, sourceRoot)
    assert.equal(configuration.timeoutMillis, plan.budget)
    assert.deepEqual(configuration.inputExportRequest.sources, sources)
    const { pbt, symbolic } = decode(campaign, log)
    const initial = prefix(name, seed, plan.prefix)
    const received = pbt.map(x => x.args)
    assert.deepEqual(received, initial.slice(0, received.length))
    row.prefixDigest = digest(JSON.stringify(received))
    row.pbt = pbt.length
    row.symbolic = symbolic.length
    row.status = result.symbolic?.status
    row.stop = result.stop
    row.confirmation = result.confirmation?.status
    row.omitted = result.symbolic?.omittedCompletedInputs
    row.unresolved = result.symbolic?.solverStatistics?.unresolvedHardQueries
    row.checks = result.symbolic?.solverStatistics?.checks
    const guide = result.symbolic?.edgeGuidance
    if (guide) {
      assert.equal(guide.prioritizeNativeReplay, prioritize)
      const marker = guide.diagnostics.find(s => s.startsWith('Coverage selector: '))
      const expected = [policy, 'BFS', 'original'].find(selector =>
        marker === 'Coverage selector: ' + selector + ' (requested ' + policy + ', evidence ' + guide.evidenceStatus + ')')
      assert.ok(expected, 'Unverified selector: ' + marker)
      row.active = expected
      row.evidence = guide.evidenceStatus
      row.counts = guide.selectionCounts
    }

    for (const [phase, entries] of [['prefix', pbt], ['symbolic', symbolic]]) {
      for (const entry of entries) {
        assert.ok(inDomains(entry.args, domains[name]))
        const hit = program.evaluate(entry.args)
        assert.equal(hit.value, entry.value)
        assert.ok(entry.ms >= 0 && entry.ms <= plan.budget)
        row.rows.push({ ...entry, phase, mask: hit.mask })
      }
    }
    const onlyConfirmation = { ...result, symbolicInputReplays: [], symbolicGoalReplays: [] }
    const official = decode({ ...campaign, result: onlyConfirmation }, log).symbolic
    if (official.length) {
      assert.equal(official.length, 1)
      assert.equal(official[0].value, false)
      row.official = official[0].ms
    }
    const stamp = result.confirmationFinishedAtMillis
    if (Number.isSafeInteger(stamp) && stamp >= 0 && stamp <= elapsed) row.reportedAt = wall - elapsed + stamp

    const receipts = [...(result.symbolicInputReplays || []), ...(result.symbolicGoalReplays || [])]
    row.receipts = receipts.map(r => {
      const time = r.nativeValidationFinishedAtMillis
      const ms = Number.isSafeInteger(time) && time >= 0 && time <= elapsed ? wall - elapsed + time : null
      return { ms, value: r.replay?.outcome, admission: r.replay?.admission,
        reused: !!r.reusedConfirmation, completed: r.completedWithinDeadline === true }
    })
    const errors = []
    if (log.watchdog) errors.push('watchdog')
    if (result.stop !== 'COMPLETED') errors.push(result.diagnostic || result.stop || 'incomplete')
    if (pbt.length !== plan.prefix) errors.push('incomplete prefix')
    if (policy !== row.active) errors.push('inactive selector')
    if (row.omitted) errors.push('omitted inputs')
    if (row.unresolved) errors.push('unresolved queries')
    if (errors.length) row.error = errors.join(', ')
    return row
  }

  return { budget: plan.budget, prefix: plan.prefix, trials: finish.logs.map(audit) }
}

if (require.main === module) console.log(JSON.stringify(inspect(resolve(process.argv[2])), null, 2))
