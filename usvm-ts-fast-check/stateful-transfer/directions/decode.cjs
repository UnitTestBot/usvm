'use strict'

const assert = require('node:assert/strict')
const { join } = require('node:path')
const { isDeepStrictEqual } = require('node:util')
const { inDomains } = require('../admission.cjs')
const { digest } = require('../snapshot.cjs')
const { mode } = require('./native.cjs')

function number(cell) {
  assert.equal(cell.kind, 'number')
  assert.equal(cell.value, 'finite')
  assert.match(cell.bits, /^[a-f0-9]{16}$/i)
  return Buffer.from(cell.bits, 'hex').readDoubleBE()
}

function decode(campaign, clock) {
  const { property, result, configuration, metadata } = campaign
  const { id: propertyId, ...definition } = property
  const { concrete, symbolicInputReplays = [], symbolicGoalReplays = [], confirmation } = result
  const { wall, elapsed } = clock
  assert.equal(propertyId, clock.name + '.study')
  assert.equal(result.propertyId, propertyId)
  assert.equal(result.mode, mode[clock.arm])
  assert.equal(configuration.seed, clock.seed)
  assert.equal(elapsed, result.elapsedMillis)
  assert.ok(Number.isSafeInteger(elapsed) && elapsed >= 0 && Number.isFinite(wall) && wall >= elapsed)

  const domains = property.inputs.map(({ domain }) => {
    assert.equal(domain.kind, 'integer')
    return [domain.min, domain.max]
  })
  const sources = configuration.inputExportRequest.sources
  const identity = {
    manifestSha256: digest(JSON.stringify({ propertyId, ...definition })),
    sourceSha256: Object.fromEntries(sources.map(s => [join(metadata.sourceRoot, s.module), s.sha256])),
  }

  // Charge all process overhead before each observation. The concrete
  // generator reports a single receipt for the entire batch.
  function when(stamp) {
    if (!Number.isSafeInteger(stamp) || stamp < 0 || stamp > elapsed) return null
    const ms = wall - elapsed + stamp
    return ms <= configuration.timeoutMillis ? ms : null
  }

  function tuple(cells) {
    const args = cells.map(number)
    assert.ok(inDomains(args, domains), 'Invalid integer tuple')
    return args
  }

  const pbt = []
  const batch = concrete?.inputExport
  const received = when(result.pbtReceivedAtMillis)
  if (batch && received !== null) {
    assert.equal(concrete.propertyId, propertyId)
    assert.equal(batch.propertyId, propertyId)
    assert.deepEqual(batch.verifiedSources, sources)
    for (const { phase, admission, input, outcome } of batch.records) {
      const generated = phase === 'generation' || phase === 'explicit'
      const captured = input?.status === 'captured' && !input.reason && input.value?.kind === 'array'
      const finished = outcome === 'holds' || outcome === 'false'
      if (!generated || admission !== 'admitted' || !captured || !finished) continue

      pbt.push({ args: tuple(input.value.elements), ms: received, value: outcome === 'holds' })
    }
  }

  const first = new Map()
  function record(candidate, replay, stamp) {
    const ms = when(stamp)
    const native = replay?.admission === 'ADMITTED' && replay.runtimeVersion && !replay.diagnostic
    if (ms === null || !native) return
    if (replay.outcome !== 'HOLDS' && replay.outcome !== 'FALSE') return

    const coverage = replay.coverage
    const single = coverage?.admittedInvocations === 1 && coverage.provenance?.request?.admittedOnly === true
    const stale = coverage?.diagnostics?.some(d => d.code === 'coverage.source.stale')
    if (!single || stale) return
    assert.equal(coverage.propertyId, propertyId)
    assert.deepEqual(coverage.identity, identity)
    assert.equal(candidate.propertyId, propertyId)
    assert.equal(candidate.target.id, property.predicate.exportName)
    assert.equal(candidate.target.role, 'PROPERTY')
    assert.equal(candidate.manifestSha256, identity.manifestSha256)
    assert.deepEqual(candidate.sources, sources)

    const args = tuple(candidate.inputs)
    const value = replay.outcome === 'HOLDS'
    const key = JSON.stringify(args)
    const previous = first.get(key)
    if (previous) assert.equal(previous.value, value, 'Contradictory native outcomes')
    if (!previous || ms < previous.ms) first.set(key, { args, ms, value })
  }

  // A reused receipt has no independent execution. Guided search can
  // also have a genuine earlier replay of the final counterexample.
  for (const receipt of [...symbolicInputReplays, ...symbolicGoalReplays]) {
    if (receipt.completedWithinDeadline !== true || receipt.reusedConfirmation) continue
    record(receipt.candidate, receipt.replay, receipt.nativeValidationFinishedAtMillis)
  }

  const confirmed = confirmation?.status === 'CONFIRMED_PROPERTY_VIOLATION' && !confirmation.diagnostic
  if (confirmed) {
    const { originalReplay, candidate } = confirmation
    const matched = originalReplay?.targetMatched === true && originalReplay.outcome === 'FALSE'
    const original = isDeepStrictEqual(candidate.inputs, result.symbolic?.inputs)
    if (matched && original && candidate.target.expectedOutcome === 'FALSE') {
      record(candidate, originalReplay, result.confirmationFinishedAtMillis)
    }
  }

  return { pbt, symbolic: [...first.values()].sort((a, b) => a.ms - b.ms) }
}

module.exports = { decode }
