'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { digest } = require('../snapshot.cjs')
const { decode } = require('./decode.cjs')

const propertyId = 'control.study'
const sources = [{ module: 'subject.ts', sha256: digest('control') }]
const predicate = { module: 'subject.ts', exportName: 'property' }
const inputs = [0, 1, 2].map(i => ({ name: 'q' + i, domain: { kind: 'integer', min: 1, max: 3600000 } }))
const manifestSha256 = digest(JSON.stringify({ propertyId, inputs, predicate }))
const identity = { manifestSha256, sourceSha256: { '/src/subject.ts': sources[0].sha256 } }
const clock = { name: 'control', arm: 'G', seed: 806311, wall: 1025.5, elapsed: 1000 }

function cells(args) {
  return args.map(n => {
    const buf = Buffer.alloc(8)
    buf.writeDoubleBE(n)
    return { kind: 'number', value: 'finite', bits: buf.toString('hex') }
  })
}

function fixture() {
  return {
    property: { id: propertyId, inputs, predicate },
    metadata: { sourceRoot: '/src' },
    configuration: { seed: clock.seed, timeoutMillis: 1100, inputExportRequest: { sources } },
    result: {
      propertyId, mode: 'COVERAGE_FEEDBACK', elapsedMillis: clock.elapsed, pbtReceivedAtMillis: 250,
      concrete: { propertyId, inputExport: { propertyId, verifiedSources: sources, records: [] } },
      symbolicInputReplays: [], symbolicGoalReplays: [],
    },
  }
}

function receipt(args, stamp) {
  const target = { id: 'property', role: 'PROPERTY' }
  const candidate = { propertyId, target, inputs: cells(args), sources, manifestSha256 }
  const outcome = new Set(args).size === 1 ? 'FALSE' : 'HOLDS'
  const coverage = {
    propertyId, identity, admittedInvocations: 1, provenance: { request: { admittedOnly: true } },
  }
  const replay = { admission: 'ADMITTED', runtimeVersion: 'v22', outcome, targetMatched: outcome === 'FALSE', coverage }
  return { candidate, replay, completedWithinDeadline: true, nativeValidationFinishedAtMillis: stamp }
}

function confirm(result, entry) {
  const target = { ...entry.candidate.target, expectedOutcome: 'FALSE' }
  result.symbolic = { inputs: entry.candidate.inputs }
  result.confirmation = {
    status: 'CONFIRMED_PROPERTY_VIOLATION', candidate: { ...entry.candidate, target }, originalReplay: entry.replay,
  }
  result.confirmationFinishedAtMillis = 940
}

test('the whole admitted PBT batch has one receipt time and retains repetitions', () => {
  const campaign = fixture()
  const args = [11, 23, 47]
  const input = { status: 'captured', value: { kind: 'array', elements: cells(args) } }
  const row = { phase: 'generation', admission: 'admitted', outcome: 'holds', input }
  campaign.result.concrete.inputExport.records.push(
    row, { ...row, admission: 'rejected' }, { ...row, phase: 'shrink' }, { ...row, outcome: 'pending' },
    { ...row, input: { status: 'truncated' } }, { ...row, phase: 'explicit' },
  )

  const { pbt } = decode(campaign, clock)

  const expected = { args, ms: 275.5, value: true }
  assert.deepEqual(pbt, [expected, expected])
})

test('an earlier native replay and canonical confirmation count once at the earlier time', () => {
  const campaign = fixture()
  const hit = receipt([5, 5, 5], 412)
  campaign.result.symbolicInputReplays.push(receipt([1, 2, 3], 870), hit)
  campaign.result.symbolicGoalReplays.push(receipt([7, 8, 9], 730))
  confirm(campaign.result, hit)

  const { symbolic } = decode(campaign, clock)

  assert.deepEqual(symbolic, [
    { args: [5, 5, 5], ms: 437.5, value: false },
    { args: [7, 8, 9], ms: 755.5, value: true },
    { args: [1, 2, 3], ms: 895.5, value: true },
  ])
})

test('a reused receipt alone cannot establish a violation', () => {
  const campaign = fixture()
  const hit = receipt([6, 6, 6], 941)
  campaign.result.symbolicInputReplays.push({ ...hit, reusedConfirmation: true })

  const before = decode(campaign, clock)
  confirm(campaign.result, hit)
  const after = decode(campaign, clock)

  assert.deepEqual(before.symbolic, [])
  assert.deepEqual(after.symbolic, [{ args: [6, 6, 6], ms: 965.5, value: false }])
})

test('missing, rejected, stale and late evidence earns no coverage', () => {
  const campaign = fixture()
  const hit = receipt([1, 1, 1], 875)
  const { replay } = hit
  campaign.configuration.timeoutMillis = 900
  campaign.result.symbolicInputReplays.push(
    hit, { ...hit, completedWithinDeadline: false, nativeValidationFinishedAtMillis: 400 },
    { ...hit, nativeValidationFinishedAtMillis: null, discoveredAtMillis: 100 },
    { ...hit, nativeValidationFinishedAtMillis: 200, replay: { ...replay, admission: 'REJECTED' } },
    { ...hit, nativeValidationFinishedAtMillis: 250, replay: { ...replay, diagnostic: 'coverage.source.stale' } },
    { ...hit, nativeValidationFinishedAtMillis: 300, replay: { ...replay, runtimeVersion: null } },
  )
  confirm(campaign.result, hit)

  const { symbolic } = decode(campaign, clock)

  assert.deepEqual(symbolic, [])
})

test('the clock, source identity and integer encoding must belong to the study', () => {
  const campaign = fixture()
  const check = receipt([1, 2, 3], 500)
  campaign.result.symbolicInputReplays.push(check)

  assert.throws(() => decode(campaign, { ...clock, arm: 'S' }))
  assert.throws(() => decode(campaign, { ...clock, elapsed: 999 }))
  check.candidate.manifestSha256 = digest('other')
  assert.throws(() => decode(campaign, clock))

  check.candidate.manifestSha256 = manifestSha256
  check.candidate.inputs[0].bits = '0000'
  assert.throws(() => decode(campaign, clock))
  for (const value of [-0, 1.25, 3600001, Infinity, NaN]) {
    check.candidate.inputs = cells([1, 2, value])
    assert.throws(() => decode(campaign, clock), /Invalid integer tuple/)
  }
})
