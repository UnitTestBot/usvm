'use strict'

const assert = require('node:assert/strict')
const { isDeepStrictEqual } = require('node:util')
const { createRequire } = require('node:module')
const adapter = createRequire(require.resolve('../../fast-check-adapter/package.json'))
const ts = adapter('typescript')
const { hasFields, isDenseArray } = require('../admission.cjs')
const { read } = require('./fetch.cjs')
const { files } = require('./sources.json')

const domains = [[0, 10000]]
const experimentLength = { minLength: 20, maxLength: 40 }

const projection = `export function observe(q0: number, a: number, b: number): number {
  return q0 * b - 10000 * a;
}`

const changes = {
  'strict-rank': ['totalToCurrentIndex >= countAtPercentile', 'totalToCurrentIndex > countAtPercentile'],
  'skip-last-bucket': ['i <= lastIndex; i = i === 0 ?', 'i < lastIndex; i = i === 0 ?'],
}
const edits = Object.keys(changes)

function instrument(name, source) {
  const tree = ts.createSourceFile(name, source, ts.ScriptTarget.Latest, true)
  const inserts = []

  function visit(node) {
    if (ts.isIfStatement(node)) {
      const { line, character } = tree.getLineAndCharacterOfPosition(node.getStart(tree))
      const id = name + ':' + (line + 1) + ':' + (character + 1)
      inserts.push([node.expression.getStart(tree), 'hit("' + id + '", ('], [node.expression.end, '))'])
    }
    ts.forEachChild(node, visit)
  }

  visit(tree)
  for (const [position, value] of inserts.sort((a, b) => b[0] - a[0])) {
    source = source.slice(0, position) + value + source.slice(position)
  }
  return source
}

function compile(source) {
  const { outputText, diagnostics } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    reportDiagnostics: true,
  })
  assert.deepEqual(diagnostics, [])
  return new Function('exports', 'require', 'hit', outputText)
}

const modules = new Map()

function loadHistogram(variant, traced, hit) {
  const instances = new Map()

  function load(id) {
    if (instances.has(id)) return instances.get(id)
    const name = 'src/' + id.slice(2) + '.ts'
    assert.ok(id.startsWith('./') && files.includes('upstream/' + name))

    const edit = name === 'src/JsHistogram.ts' && variant !== 'original'
    const key = [name, edit ? variant : 'original', traced].join('/')
    if (!modules.has(key)) {
      let source = read('upstream/' + name)
      if (edit) {
        const [before, after] = changes[variant]
        assert.equal(source.split(before).length, 2)
        source = source.replace(before, after)
      }
      modules.set(key, compile(traced ? instrument(name, source) : source))
    }

    const instance = {}
    instances.set(id, instance)
    modules.get(key)(instance, load, hit)
    return instance
  }

  return load('./Int32Histogram').default
}

// Keep the upstream author's three reference functions and the complete fast-check body.
// The only builder configuration used here is the 32-bit, auto-resizing JavaScript variant.
const spec = read('upstream/src/Histogram.fc.spec.ts')
function excerpt(from, until) {
  const start = spec.indexOf(from)
  const end = spec.indexOf(until, start)
  assert.ok(start >= 0 && end > start)
  return spec.slice(start, end)
}

const scans = excerpt('const bruteForceValueAtPercentile =', '// Zeros')
const callback = excerpt('(values, subtracted, percentile) => {', '\n          ),')
const arbitrary = excerpt('const arbValue =', '[32, "packed"].forEach')
const generators = compile("import * as fc from 'fast-check'\n" + arbitrary +
  '\nexport { arbValue, arbValues, arbPercentile }')

function inputs(fc) {
  const exported = {}
  generators(exported, () => fc)
  return exported
}

function originalInputs(fc) {
  const { arbValues, arbPercentile } = inputs(fc)
  const mask = fc.array(fc.boolean(), { minLength: 40, maxLength: 40 })
  return fc.tuple(arbValues, mask, arbPercentile)
}

function sample(fc) {
  const { arbValue } = inputs(fc)
  const setup = fc.record({
    lowest: fc.constantFrom(1, 1000),
    values: fc.array(arbValue, { ...experimentLength, size: 'max' }),
    subtracted: fc.array(fc.boolean(), { minLength: 40, maxLength: 40 }),
  })

  return fc.record({ setup, query: fc.tuple(fc.integer({ min: 0, max: 10000 })) })
}

function aware(setup, query, index, observations) {
  if (!observations.length) return query

  const [cumulative, total] = observations[index % observations.length]
  const delta = [0, -1, 1][Math.floor(index / observations.length) % 3]
  const boundary = Math.round(10000 * cumulative / total)
  return [Math.max(0, Math.min(10000, boundary + delta))]
}

function percentile(q0) {
  if (q0 === 0 || q0 === 10000) return q0 / 100

  // The first representable number above a hundredth of a percent.
  const p = q0 / 100
  return p + Math.pow(2, Math.floor(Math.log2(p)) - 52)
}

function validate({ lowest, values, subtracted }) {
  if (lowest !== 1 && lowest !== 1000) throw new RangeError('Invalid histogram resolution')
  const validValues = Array.isArray(values) && values.length <= 40 && isDenseArray(values, values.length) &&
    values.every(value => Number.isSafeInteger(value) && value >= 0)
  const validFlags = isDenseArray(subtracted, 40) && subtracted.every(flag => typeof flag === 'boolean')
  if (!validValues || !validFlags) throw new RangeError('Invalid histogram input')
}

// The author controls and small regression examples also use arrays shorter than 20.
function validateSetup(setup) {
  if (!hasFields(setup, ['lowest', 'values', 'subtracted'])) throw new RangeError('Invalid histogram setup')
  validate(setup)

  const valid = setup.values.length >= experimentLength.minLength && setup.values.every(value => !Object.is(value, -0))
  if (!valid) throw new RangeError('Histogram values outside the experiment domain')
}

const compiled = {}
compile(scans + '\nexport function check(buildJs, expect, values, subtracted, percentile) {\n' +
  '  const predicate = ' + callback + '\n  predicate(values, subtracted, percentile)\n}')(compiled)
const clients = new Map()

function run(setup, query, variant = 'original', hit) {
  const validQuery = Array.isArray(query) && query.length === 1 &&
    Number.isInteger(query[0]) && query[0] >= 0 && query[0] <= 10000
  if (!validQuery) throw new RangeError('Invalid percentile index')
  return runAtPercentile(setup, percentile(query[0]), variant, hit)
}

function runAtPercentile(setup, requested, variant = 'original', hit) {
  validate(setup)
  const validPercentile = Number.isFinite(requested) && requested >= 0 && requested <= 100
  if (!validPercentile) throw new RangeError('Invalid percentile')
  if (variant !== 'original' && !Object.hasOwn(changes, variant)) throw new Error('Unknown edit ' + variant)

  const traced = Boolean(hit)
  const key = [variant, traced].join('/')
  if (!clients.has(key)) {
    const client = {}
    client.Histogram = loadHistogram(variant, traced, (id, value) => client.hit(id, value))
    clients.set(key, client)
  }

  const client = clients.get(key)
  const { lowest, values, subtracted } = setup

  function buildJs() {
    const histogram = new client.Histogram(lowest, 2 * lowest, 3)
    histogram.autoResize = true
    return histogram
  }

  let rank
  let buckets
  function expect(actual) {
    return {
      toBe(expected) {
        rank = { actual, expected, percentile: requested }
      },
      toStrictEqual(expected) {
        buckets = { actual, expected }
      },
    }
  }

  const previous = client.hit
  client.hit = hit
  try {
    compiled.check(buildJs, expect, values, subtracted, requested)
  } finally {
    client.hit = previous
  }

  const total = buckets.expected.reduce((sum, entry) => sum + entry.count, 0)
  let cumulative = 0
  const observations = buckets.expected.map(entry => {
    cumulative += entry.count
    return [cumulative, total]
  })

  const sameRank = Object.is(rank.actual, rank.expected)
  const sameBuckets = isDeepStrictEqual(buckets.actual, buckets.expected)
  if (!sameRank) return { ok: false, observations, failure: 'Percentile mismatch ' + JSON.stringify(rank) }
  if (!sameBuckets) return { ok: false, observations, failure: 'Iterator mismatch ' + JSON.stringify(buckets) }
  return { ok: true, observations }
}

function full(setup) {
  validate(setup)
  return `import Int32Histogram from "./upstream/src/Int32Histogram";
import JsHistogram from "./upstream/src/JsHistogram";
${scans}
${percentile.toString().replace('percentile(q0)', 'percentile(q0: number): number')}

function buildJs(): Int32Histogram {
  const histogram = new Int32Histogram(${setup.lowest}, ${2 * setup.lowest}, 3);
  histogram.autoResize = true;
  return histogram;
}

export function property(q0: number): boolean {
  const values: number[] = ${JSON.stringify(setup.values)};
  const subtracted: boolean[] = ${JSON.stringify(setup.subtracted)};
  const histogram = buildJs();
  const other = buildJs();
  values.forEach((v, i) => {
    histogram.recordValue(v);
    if (subtracted[i]) {
      other.recordValue(v);
    }
  });
  histogram.subtract(other);
  const p = percentile(q0);
  if (histogram.getValueAtPercentile(p) !== bruteForceValueAtPercentile(histogram, p)) return false;
  const actual = iteratedRecordedValues(histogram);
  const expected = bruteForceRecordedValues(histogram);
  if (actual.length !== expected.length) return false;
  for (let i = 0; i < actual.length; i++) {
    if (actual[i].value !== expected[i].value || actual[i].count !== expected[i].count) return false;
  }
  return true;
}
`
}

// For the separate specialization control, run the pinned test up to its first assertion.
// The iterator check is independent of the percentile and uses the same two upstream scans.
function specializationState(setup) {
  validateSetup(setup)
  const start = callback.indexOf('{')
  const stop = callback.indexOf('expect(histogram.getValueAtPercentile(')
  assert.ok(start >= 0 && stop > start)

  const prefix = {}
  compile(scans + `
export function prepare(buildJs, values, subtracted) ${callback.slice(start, stop)}
  return { histogram, actual: iteratedRecordedValues(histogram), expected: bruteForceRecordedValues(histogram) }
}
`)(prefix)

  const Histogram = loadHistogram('original', false)
  const { lowest, values, subtracted } = setup
  function buildJs() {
    const histogram = new Histogram(lowest, 2 * lowest, 3)
    histogram.autoResize = true
    return histogram
  }

  const { histogram, actual, expected } = prefix.prepare(buildJs, values, subtracted)
  return { histogram, iteratorMatches: isDeepStrictEqual(actual, expected) }
}

module.exports = {
  domains, sample, validateSetup, run, aware, edits, projection, full, files, originalInputs, runAtPercentile,
  specializationState,
}
