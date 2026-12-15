'use strict'

const fs = require('node:fs')
const { join, resolve } = require('node:path')
const assert = require('node:assert/strict')
const { prefix, encode, decode, executable, digest, write, fc, ts } = require('../contrast/support.cjs')
const { domains } = require('../contrast/cases.cjs')
const { observer } = require('./outcomes.cjs')
const { decode: receipts } = require('./decode.cjs')
const { load } = require('./native.cjs')

const [directory, name, seedText, arm] = process.argv.slice(2)
const seed = Number(seedText)
const root = resolve(directory)
const plan = load(join(root, 'plan.json'))
const dir = join(root, name, seedText, arm)
const limit = plan.budgets[arm]
const elapsed = () => performance.now()
const scope = observer(name)
const limits = domains[name]
const initial = prefix(name, seed, plan.prefix)
const key = args => args.join(',')
const donated = []
if (arm === 'seeded' || arm === 'holds') {
  const donor = join(root, '..', 'native', name, seedText, 'S')
  const clock = load(join(donor, 'clock.json'))
  const raw = fs.readFileSync(join(donor, 'campaign.json'))
  assert.equal(digest(raw), clock.hash)

  const { symbolic } = receipts(JSON.parse(raw), clock)
  for (const entry of symbolic) {
    if (arm === 'seeded' || entry.value) donated.push(entry.args)
  }
}
const duplicates = new Set([...initial, ...donated].map(key))
const rows = []
const phases = {}
const out = fs.openSync(join(dir, 'inputs.bin'), 'wx')
const buf = Buffer.alloc(limits.length * 4 * 16384)
let offset = 0
let calls = 0
let active
let hitLimit = false
function flush() {
  let written = 0
  while (written < offset) written += fs.writeSync(out, buf, written, offset - written)
  offset = 0
}

function observe(q, phase, value, mask, ms) {
  const counts = phases[phase] ??= {}
  const count = counts[mask] ?? 0
  if (!count) rows.push({ phase, call: calls, args: q, ms, mask, value })
  counts[mask] = count + 1
}

function test(q, phase, traced) {
  const { value, mask } = scope.evaluate(q)
  if (traced && value !== traced(...q)) throw new Error('Trace mismatch')
  const ms = elapsed()
  if (ms >= limit) {
    hitLimit = true
    return false
  }

  if (phase === 'mutation' && duplicates.has(key(q))) phase = 'copy'
  calls++
  for (const n of q) {
    buf.writeUInt32LE(n, offset)
    offset += 4
  }
  if (offset === buf.length) flush()

  observe(q, phase, value, mask, ms)
  if (phase === 'mutation' || phase === 'pbt') active.add(mask)
  return true
}

function finish() {
  const wall = elapsed()
  flush()
  fs.closeSync(out)
  const saturated = active.size === scope.total
  assert.ok(hitLimit || saturated)
  write(join(dir, 'result.json'), { name, seed, arm, limit, wall, calls, fc: fc.__version, ts: ts.version,
    initial: digest(JSON.stringify(initial)), donated, rows, phases, saturated, hitLimit })
}

function plain() {
  active = new Set()
  const generators = limits.map(([min, max]) => fc.integer({ min, max }))
  const property = fc.property(fc.tuple(...generators), q => {
    if (calls < initial.length) assert.deepEqual(q, initial[calls])
    const more = test(q, 'pbt') && active.size < scope.total
    return more
  })
  const run = fc.check(property, { numRuns: 1e9, seed, endOnFailure: true })
  if (run.errorInstance && run.errorInstance.message !== 'Property failed by returning false') {
    throw run.errorInstance
  }
  finish()
}

async function combined() {
  active = new Set()
  const { fuzzer } = require(join(root, '..', 'package'))
  const { run: traced } = executable(name, (i, a, b, op) => {
    const value = fuzzer.tracer.traceNumberCmp(a, b, op, i + 1)
    fuzzer.coverageTracker.incrementCounter(i * 2 + Number(value))
    return value
  })

  const corpus = join(dir, 'seeds')
  fs.mkdirSync(corpus)
  for (const q of initial) test(q, 'prefix')
  for (const q of donated) test(q, 'replay')
  const source = initial.concat(donated)
  for (const [i, q] of source.entries()) fs.writeFileSync(join(corpus, String(i)), encode(q))

  const options = ['sample', corpus, '-seed=' + seed, '-max_len=' + 4 * limits.length,
    '-use_value_profile=1', '-max_total_time=' + (Math.ceil(limit / 1000) + 3), '-print_final_stats=1']
  const stop = new Error('Measurement finished')
  function visit(bytes) {
    const admitted = test(decode(bytes, limits), 'mutation', traced)
    if (!admitted || active.size === scope.total) throw stop
  }
  try {
    await fuzzer.startFuzzing(visit, options, () => { throw new Error('Interrupted') })
  } catch (error) {
    if (error !== stop) throw error
  }
  finish()
}

if (arm === 'P') plain()
else combined()
