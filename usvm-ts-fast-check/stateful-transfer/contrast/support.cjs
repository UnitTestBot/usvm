'use strict'

const fs = require('node:fs')
const assert = require('node:assert/strict')
const { createRequire } = require('node:module')
const dependency = createRequire(require.resolve('../../fast-check-adapter/package.json'))
const ts = dependency('typescript')
const fc = dependency('fast-check')
const { digest } = require('../snapshot.cjs')
const { inDomains } = require('../admission.cjs')
const { spec, domains } = require('./cases.cjs')

function prefix(name, seed, count) {
  const numbers = domains[name].map(([min, max]) => fc.integer({ min, max }))
  return fc.sample(fc.tuple(...numbers), { seed, numRuns: count })
}

function encode(q) {
  const bytes = Buffer.alloc(q.length * 4)
  for (let i = 0; i < q.length; i++) bytes.writeUInt32LE(q[i], 4 * i)
  return bytes
}

// Each in-range integer is represented directly. No discarded inputs.
// A short record is zero-extended. All numbers are nonnegative.
function decode(bytes, limits) {
  const values = []
  for (let i = 0; i < limits.length; i++) {
    const offset = 4 * i
    const n = Math.min(4, bytes.length - offset)
    const raw = n < 1 ? 0 : bytes.readUIntLE(offset, n)
    const [lo, hi] = limits[i]
    const direct = raw >= lo && raw <= hi
    values.push(direct ? raw : lo + raw % (hi - lo + 1))
  }
  return values
}

// Independent criteria in smaller units. Products are exact JS integers here.
function expected(name, q) {
  const [x, y, z, w, t] = q
  switch (name) {
    case 'events': return !(x * 1001 === z * 30 && y === z * 48)
    case 'control': return new Set(q).size !== 1
    case 'clips': return !((x + y) * 25 === z * 24 && (z + w) * 6 === t * 5)
    case 'shifts': return !(z - x === y && t - z === w)
    default: throw new Error('Unknown law')
  }
}

function executable(name, compare) {
  const input = spec(name).full()
  const sites = []
  // Only the four listed programs use this adapter. All their comparisons
  // are between scalar identifiers. Evaluate each operand exactly once.
  const instrumented = input.replace(/\b(\w+) (===|!==) (\w+)\b/g, (source, a, op, b) => {
    const id = sites.push(source) - 1
    return 'probe(' + id + ', ' + a + ', ' + b + ', "' + op + '")'
  })
  assert.equal(sites.length, input.match(/===|!==/g).length)
  const result = ts.transpileModule(compare ? instrumented : input, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    reportDiagnostics: true,
  })
  assert.deepEqual(result.diagnostics, [])
  const api = {}
  new Function('exports', 'probe', result.outputText)(api, compare)
  return { run: api.property, sites }
}

function verify(name, run, q) {
  assert.ok(inDomains(q, domains[name]))
  const result = run(...q)
  assert.equal(result, expected(name, q))
  return result
}

function write(file, value) {
  fs.writeFileSync(file, JSON.stringify(value, null, 2) + '\n', { flag: 'wx' })
}

module.exports = { prefix, encode, decode, expected, executable, verify, digest, write, fc, ts }
