'use strict'

const { isDeepStrictEqual } = require('node:util')
const ts = require('../fast-check-adapter/node_modules/typescript')
const { validateInput } = require('./admission.cjs')

// Cache the pure observation function, never its inputs or replay results.
const projections = new Map()

function observe(source, query, row) {
  if (!projections.has(source)) {
    const { outputText, diagnostics } = ts.transpileModule(source, {
      compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
      reportDiagnostics: true,
    })
    if (diagnostics.length) throw new Error('Invalid observation function')

    const api = {}
    new Function('exports', outputText)(api)
    projections.set(source, api.observe)
  }

  return projections.get(source)(...query, ...row)
}

function checkObservation(subject, query, rows, observation) {
  if (!observation) return null
  const row = rows[observation.index]
  const sameRow = row && isDeepStrictEqual(row, observation.values)
  if (!sameRow) return { status: 'stale' }

  const distance = observe(subject.projection, query, row)
  return { status: distance === 0 ? 'matched' : 'missed', distance }
}

function runFresh(subject, input, variant, hit) {
  const { setup, query } = structuredClone(input)
  return subject.run(setup, query, variant, hit)
}

// An intermediate result and a completed symbolic path are separate from the full verdict.
// Only a timely, repeatable execution of the original property can supply source outcomes.
function replay(subject, input, options = {}) {
  const { prediction = null, deadline = Infinity, now = () => performance.now() } = options
  const record = { input, prediction, intermediate: null, concrete: null, outcomes: [] }

  try {
    validateInput(subject, input)
  } catch (error) {
    if (!(error instanceof RangeError)) throw error
    return { ...record, status: 'rejected', reason: error.message }
  }

  if (now() >= deadline) return { ...record, status: 'skipped' }

  // Avoid allocating a new ID string on each iteration of a long scan.
  const taken = new Set()
  const skipped = new Set()
  function hit(id, value) {
    const outcomes = value ? taken : skipped
    outcomes.add(id)
    return value
  }

  try {
    record.concrete = runFresh(subject, input, 'original')
    if (now() >= deadline) return { ...record, status: 'late' }

    const traced = runFresh(subject, input, 'original', hit)
    const agrees = isDeepStrictEqual(record.concrete, traced)
    if (!agrees) return { ...record, status: 'inconsistent', traced }

    const { observations, ok } = record.concrete
    record.intermediate = checkObservation(subject, input.query, observations, prediction?.observation)

    // The short client returns false when it reaches the observation equality.
    // Compare that prediction only with the observation, never with the full verdict.
    const definitive = prediction?.expectedOutcome === 'FALSE' || prediction?.expectedOutcome === 'HOLDS'
    if (prediction?.kind === 'short' && definitive) {
      const expected = prediction.expectedOutcome === 'FALSE' ? 'matched' : 'missed'
      record.predictionAgrees = record.intermediate?.status === expected
    }
    const predictsProperty = prediction?.kind === 'full' || prediction?.kind === 'specialized'
    if (predictsProperty && typeof prediction.expected === 'boolean') {
      record.predictionAgrees = prediction.expected === ok
    }
    if (predictsProperty && prediction.expectedOutcome === 'THREW') {
      // A passing native run contradicts a throw. A failed check alone cannot confirm its cause.
      record.predictionAgrees = ok ? false : null
    }
    const outcomes = [...Array.from(taken, id => id + ':true'), ...Array.from(skipped, id => id + ':false')].sort()
    if (now() >= deadline) return { ...record, status: 'late' }

    return { ...record, status: 'completed', outcomes }
  } catch (error) {
    return { ...record, status: 'error', reason: error.message }
  }
}

// Independent, retrospective scoring. No edited execution can supply generation feedback.
function scoreEdit(subject, input, variant) {
  if (!subject.edits.includes(variant)) throw new RangeError('Unknown edit ' + variant)
  validateInput(subject, input)

  const original = runFresh(subject, input, 'original')
  if (!original.ok) return 'original-failed'

  const first = runFresh(subject, input, variant)
  if (first.ok) return 'survived'

  const second = runFresh(subject, input, variant)
  return isDeepStrictEqual(first, second) ? 'detected' : 'inconsistent'
}

module.exports = { replay, scoreEdit }
