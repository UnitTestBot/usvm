'use strict'

const assert = require('node:assert/strict')
const { createHash } = require('node:crypto')
const fs = require('node:fs')
const { tmpdir } = require('node:os')
const { join } = require('node:path')
const test = require('node:test')
const ts = require('../fast-check-adapter/node_modules/typescript')
const subject = require('./queue/subject.cjs')
const { prepare, convert, runSymbolic, verifyCampaign } = require('./symbolic.cjs')

const setup = { date: [1970, 1, 1], times: [[0, 0, 1], [0, 0, 3], [0, 0, 2], [0, 1, 1]] }
const observation = { index: 0, values: [1] }
const base = { name: 'queue', subject, setup, seed: 806, proposalLimit: 256 }

function workdir(t) {
  const directory = fs.mkdtempSync(join(tmpdir(), 'stateful-symbolic-'))
  t.after(() => fs.rmSync(directory, { recursive: true }))
  return directory
}

test('short property requests equality with one observation and keeps both branches', t => {
  const directory = workdir(t)
  const request = prepare({ ...base, observation, directory })
  const source = fs.readFileSync(join(request.sourceRoot, 'property.ts'), 'utf8')
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  })

  const api = {}
  new Function('exports', outputText)(api)

  assert.equal(api.property(0, 0, 0, 1), false)
  assert.equal(api.property(0, 0, 0, 2), true)
  assert.deepEqual(fs.readdirSync(request.sourceRoot), ['property.ts'])
  assert.deepEqual(request.property.inputs.map(({ domain }) => [domain.min, domain.max]), subject.domains)
  assert.equal(request.mode, 'SYMBOLIC_ONLY')
  assert.equal(request.configuration.seed, base.seed)
})

test('full property includes only the pinned dependency and the complete generated client', t => {
  const directory = workdir(t)
  const pinned = require('./queue/sources.json')

  const request = prepare({ ...base, observation: null, directory })

  const sources = request.configuration.inputExportRequest.sources
  assert.deepEqual(sources.map(source => source.module).sort(), ['property.ts', ...subject.files])
  for (const { module, sha256 } of sources) {
    const source = fs.readFileSync(join(request.sourceRoot, module), 'utf8')
    assert.equal(createHash('sha256').update(source).digest('hex'), sha256)
    if (module === 'property.ts') assert.equal(source, subject.full(setup))
    else assert.equal(sha256, pinned.sha256[module])
  }
})

test('completed inputs survive a partial run without certifying the full property', () => {
  const inputs = [{ kind: 'number', value: 'finite', bits: 'c000000000000000' }]
  const completedInputs = ['HOLDS', 'FALSE', 'THREW'].map(expectedOutcome => ({ inputs, expectedOutcome }))
  const symbolic = { status: 'SOLVER_UNKNOWN', completedInputs, omittedCompletedInputs: 2 }
  const artifact = { result: { stop: 'COMPLETED', symbolic } }

  const short = convert(artifact, observation)
  const full = convert(artifact, null)

  assert.deepEqual(short.candidates[1], {
    query: [-2],
    prediction: { kind: 'short', pathCompleted: true, observation, expected: null, expectedOutcome: 'FALSE' },
  })
  assert.deepEqual(full.candidates.map(row => row.prediction.expected), [true, false, null])
  const specialized = convert(artifact, null, 'specialized')
  assert.deepEqual(specialized.candidates.map(row => row.prediction.kind), Array(3).fill('specialized'))
  assert.deepEqual(specialized.candidates.map(row => row.prediction.expected), [true, false, null])
  assert.throws(() => convert(artifact, observation, 'full'), assert.AssertionError)
  assert.equal(full.status, 'SOLVER_UNKNOWN')
  assert.equal(full.stop, 'COMPLETED')
  assert.equal(full.omitted, 2)

  inputs[0].bits = 'bad'
  assert.throws(() => convert(artifact, null), /Invalid symbolic number/)
})

test('a campaign cannot be transferred after changing the generated property', t => {
  const directory = workdir(t)
  const request = prepare({ ...base, observation, directory })
  const campaign = {
    result: { mode: request.mode, propertyId: request.property.id },
    configuration: request.configuration, property: request.property, metadata: { sourceRoot: request.sourceRoot },
  }
  verifyCampaign(request, campaign)

  fs.appendFileSync(join(request.sourceRoot, 'property.ts'), ' ')

  assert.throws(() => verifyCampaign(request, campaign), assert.AssertionError)
})

test('a depleted budget does not start a process or create a request', t => {
  const directory = workdir(t)

  const result = runSymbolic({ ...base, directory, observation, deadline: performance.now() })

  assert.deepEqual(result, { status: 'TIMEOUT', stop: 'DEADLINE', candidates: [], omitted: 0 })
  assert.deepEqual(fs.readdirSync(directory), [])
})
