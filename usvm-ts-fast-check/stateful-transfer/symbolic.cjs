'use strict'

const { spawnSync } = require('node:child_process')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const { delimiter, dirname, join } = require('node:path')
const { digest } = require('./snapshot.cjs')

const replayReserve = 500
const exitReserve = 200
const validationReserveMillis = 1800
const publicationReserveMillis = 800

function shortClient(subject, inputs, observation) {
  const values = Array.from(observation.values)
  const valid = values.length > 0 && values.every(Number.isSafeInteger)
  if (!valid) throw new RangeError('Invalid observation')

  const parameters = inputs.map(input => input.name + ': number').join(', ')
  const args = [...inputs.map(input => input.name), ...values].join(', ')

  // The engine seeks a false branch. Equality is only a goal for the short client.
  return `${subject.projection}
export function property(${parameters}): boolean {
  if (observe(${args}) === 0) return false;
  return true;
}
`
}

function prepare({ name, subject, setup, observation, directory, seed, proposalLimit, arm }) {
  subject.validateSetup(setup)
  const sourceRoot = join(directory, 'src')
  const sources = []
  function write(module, source) {
    const file = join(sourceRoot, module)
    fs.mkdirSync(dirname(file), { recursive: true })
    fs.writeFileSync(file, source, { flag: 'wx' })
    sources.push({ module, sha256: digest(source) })
  }

  const inputs = subject.domains.map(([min, max], index) => ({
    name: 'q' + index, domain: { kind: 'integer', min, max },
  }))
  const full = observation === null
  if (full) {
    const { read } = require('./' + name + '/fetch.cjs')
    for (const file of subject.files) write(file, read(file))
  }
  write('property.ts', full ? subject.full(setup) : shortClient(subject, inputs, observation))

  return {
    sourceRoot, nodeExecutable: process.execPath, mode: 'SYMBOLIC_ONLY',
    property: {
      id: name + '.' + (arm ?? (full ? 'full' : 'short')), inputs,
      predicate: { module: 'property.ts', exportName: 'property' },
    },
    configuration: {
      seed, numRuns: proposalLimit, coverageRequest: { admittedOnly: true },
      inputExportRequest: { sources, maxInvocations: 100000, maxBytes: 67108864, maxArrayElements: 64 },
    },
    completedInputLimit: proposalLimit, shrinkWitness: false, validationReserveMillis, publicationReserveMillis,
    solverType: 'YICES', solverTimeoutMillis: 250, useSoftConstraints: true,
  }
}

function decodeNumber({ kind, value, bits }) {
  const encoded = kind === 'number' && value === 'finite' && typeof bits === 'string' && /^[0-9a-f]{16}$/i.test(bits)
  if (!encoded) throw new Error('Invalid symbolic number')
  const number = Buffer.from(bits, 'hex').readDoubleBE()
  if (!Number.isFinite(number)) throw new Error('Invalid symbolic number')
  return number
}

function empty(status, stop) {
  return { status, stop, candidates: [], omitted: 0 }
}

function verifyCampaign(request, campaign) {
  assert.equal(campaign.result.mode, request.mode)
  assert.equal(campaign.result.propertyId, request.property.id)
  assert.equal(campaign.configuration.seed, request.configuration.seed)
  assert.deepEqual(campaign.property.inputs, request.property.inputs)
  assert.equal(campaign.metadata.sourceRoot, request.sourceRoot)

  const sources = request.configuration.inputExportRequest.sources
  assert.deepEqual(campaign.configuration.inputExportRequest.sources, sources)
  for (const { module, sha256 } of sources) {
    assert.equal(digest(fs.readFileSync(join(request.sourceRoot, module))), sha256)
  }
}

function convert({ result }, observation, arm) {
  const { symbolic, stop } = result
  if (!symbolic) return empty('NO_SYMBOLIC_RESULT', stop)

  const kind = arm ?? (observation === null ? 'full' : 'short')
  assert.equal(kind === 'short', observation !== null)
  const candidates = (symbolic.completedInputs ?? []).map(({ inputs, expectedOutcome }) => {
    const hasVerdict = kind !== 'short' && (expectedOutcome === 'HOLDS' || expectedOutcome === 'FALSE')
    const expected = hasVerdict ? expectedOutcome === 'HOLDS' : null
    return {
      query: inputs.map(decodeNumber),
      prediction: { kind, pathCompleted: true, observation, expected, expectedOutcome },
    }
  })
  return {
    status: symbolic.status, stop, candidates, omitted: symbolic.omittedCompletedInputs ?? 0,
    diagnostics: symbolic.diagnostics, unresolved: symbolic.solverStatistics?.unresolvedPredicates,
    unresolvedHardQueries: symbolic.solverStatistics?.unresolvedHardQueries,
    unknownChecks: symbolic.solverStatistics?.unknownChecks,
    failedChecks: symbolic.solverStatistics?.failedChecks,
  }
}

function runSymbolic(options) {
  const { deadline, directory, observation } = options
  const remaining = () => Math.floor(deadline - performance.now() - replayReserve)
  const expired = empty('TIMEOUT', 'DEADLINE')
  if (remaining() <= 0) return expired

  const { USVM_RUNTIME, USVM_ENGINE, ETS_FRONTEND_DIR, JAVA_HOME } = process.env
  const configured = USVM_RUNTIME && USVM_ENGINE && ETS_FRONTEND_DIR && JAVA_HOME
  if (!configured) return empty('MISSING_RUNTIME', 'NOT_STARTED')

  const request = prepare(options)
  const budget = remaining()
  if (budget <= validationReserveMillis + publicationReserveMillis + exitReserve) return expired
  request.configuration.timeoutMillis = budget
  request.symbolicTimeoutMillis = budget
  request.externalDeadlineEpochMillis = Date.now() + budget - exitReserve
  const requestFile = join(directory, 'request.json')
  const campaignFile = join(directory, 'campaign.json')
  fs.writeFileSync(requestFile, JSON.stringify(request, null, 2) + '\n', { flag: 'wx' })

  const args = [
    '-Xmx1350m', '-Dorg.usvm.ts.pbt.fastcheck.runtime=' + join(USVM_RUNTIME, 'arithmetic'),
    '-Djava.io.tmpdir=' + directory, '-cp', join(USVM_ENGINE, '*') + delimiter + join(USVM_RUNTIME, 'lib', '*'),
    'org.usvm.ts.pbt.cli.FastCheckCliKt', 'campaign-file', requestFile, campaignFile,
  ]
  const env = {
    ...process.env, ETS_IR_PROVIDER: 'ts-frontend', TMPDIR: directory,
    PATH: dirname(process.execPath) + delimiter + process.env.PATH,
  }
  delete env.ARKANALYZER_DIR
  const stderr = fs.openSync(join(directory, 'stderr'), 'wx')
  try {
    const timeout = remaining()
    if (timeout <= 0) return expired
    const child = spawnSync(join(JAVA_HOME, 'bin', 'java'), args, {
      env, cwd: USVM_RUNTIME, timeout, killSignal: 'SIGKILL', stdio: ['ignore', 'ignore', stderr],
    })
    const timedOut = child.error?.code === 'ETIMEDOUT'
    if (child.error && !timedOut) return empty('LAUNCH_FAILED', child.error.code)
    const termination = timedOut ? 'PROCESS_TIMEOUT' : child.signal ?? 'EXIT_' + child.status
    if (!fs.existsSync(campaignFile)) return empty(timedOut ? 'TIMEOUT' : 'NO_ARTIFACT', termination)

    try {
      const campaign = JSON.parse(fs.readFileSync(campaignFile, 'utf8'))
      verifyCampaign(request, campaign)
      const converted = convert(campaign, observation, options.arm)
      // campaign-file reserves 1 for a confirmed predicate failure and 2 for incomplete work.
      // The short predicate deliberately returns false on equality.
      converted.exitCode = child.status
      converted.confirmation = campaign.result.confirmation?.status
      const reported = [0, 1, 2].includes(child.status)
      if (!reported) converted.processError = termination
      return converted
    } catch (error) {
      fs.writeSync(stderr, '\n' + error.message + '\n')
      return empty('INVALID_ARTIFACT', 'OUTPUT_ERROR')
    }
  } finally {
    fs.closeSync(stderr)
  }
}

module.exports = { runSymbolic, prepare, convert, verifyCampaign }
