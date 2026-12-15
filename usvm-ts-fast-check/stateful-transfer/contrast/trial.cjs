'use strict'

const start = performance.now()
const fs = require('node:fs')
const { join, resolve } = require('node:path')
const assert = require('node:assert/strict')
const { spec, domains } = require('./cases.cjs')
const { prefix, encode, decode, expected, executable, verify, digest, write } = require('./support.cjs')
const { runSymbolic } = require('../symbolic.cjs')
const [root, name, seedArg, arm] = process.argv.slice(2)
const seed = Number(seedArg)
const plan = require(join(resolve(root), 'plan.json'))
const directory = join(resolve(root), String(seed), name, arm)
const limit = start + plan.budget
const source = spec(name).full()
const { run, sites } = executable(name)
const initial = prefix(name, seed, plan.prefix)
const base = {
  name, seed, arm, program: digest(source), sites, prefix: digest(JSON.stringify(initial)),
  count: initial.length,
}
assert.equal(base.program, plan.cases[name].hash)
const common = initial.filter(q => !verify(name, run, q))
base.prefixHits = common.length
base.prefixMs = performance.now() - start

function save(fields) {
  write(join(directory, 'result.json'), { ...base, ...fields })
}

function symbolic() {
  const result = runSymbolic({ directory, name: 'contrast', subject: spec(name), setup: [], observation: null,
    seed, deadline: limit, proposalLimit: 512, arm: 'full' })
  const replay = result.candidates.map(({ query, prediction }) => {
    const actual = verify(name, run, query)
    return { query, actual, agreed: actual === prediction.expected }
  })
  const match = replay.find(r => !r.actual && r.agreed)
  const elapsed = performance.now() - start
  const completed = result.status === 'VIOLATION_REACHED' && result.stop === 'COMPLETED' &&
    result.confirmation === 'CONFIRMED_PROPERTY_VIOLATION' && result.exitCode === 1 &&
    !result.unresolvedHardQueries && !result.unresolved && !result.failedChecks && !result.omitted &&
    !result.processError && replay.every(r => r.agreed)
  const hit = completed && match && elapsed < plan.budget
  save({ status: hit ? 'found' : 'incomplete', elapsed, witness: match?.query, result, replay, calls: replay.length })
}

function jazzer() {
  const { fuzzer } = require(join(resolve(root), '..', 'package'))
  const counts = Array(2 * sites.length).fill(0)
  const patterns = new Map()
  let pattern = 0
  const { run: traced } = executable(name, (site, a, b, operator) => {
    const truth = fuzzer.tracer.traceNumberCmp(a, b, operator, site + 1)
    const id = 2 * site + Number(truth)
    pattern |= 1 << id
    counts[id]++
    fuzzer.coverageTracker.incrementCounter(id)
    return truth
  })
  const limits = domains[name]
  const width = 4 * limits.length
  const corpus = join(directory, 'seeds')
  fs.mkdirSync(corpus)
  const selected = new Set()
  const patternsInPrefix = new Set()
  const classify = executable(name, (id, a, b, op) => {
    const value = op === '===' ? a === b : a !== b
    pattern |= 1 << (2 * id + Number(value))
    return value
  }).run
  for (const [i, q] of initial.entries()) {
    pattern = 0
    assert.equal(classify(...q), run(...q))
    const keep = i < plan.corpusSize || !patternsInPrefix.has(pattern)
    patternsInPrefix.add(pattern)
    if (keep) selected.add(i)
  }
  for (const i of selected) fs.writeFileSync(join(corpus, String(i)), encode(initial[i]))
  const args = ['functional-comparison', corpus, '-seed=' + seed, '-max_len=' + width, '-use_value_profile=1',
    '-max_total_time=' + (Math.ceil(plan.budget / 1000) + 2), '-print_final_stats=1']
  // Save every decoded tuple, including duplicates, for an independent replay.
  const pages = []
  let page = Buffer.allocUnsafe(width * 8192)
  let at = 0
  let calls = 0
  const done = new Error('Functional trial complete')
  function finish(status, witness) {
    const elapsed = performance.now() - start
    const log = fs.openSync(join(directory, 'inputs.bin'), 'wx')
    for (const block of [...pages, page.subarray(0, at)]) fs.writeFileSync(log, block)
    fs.closeSync(log)
    save({ args, selected: [...selected], calls, status, witness, elapsed, counts, patterns: [...patterns] })
    throw done
  }

  function visit(bytes) {
    if (performance.now() >= limit) finish('exhausted')
    pattern = 0
    const q = decode(bytes, limits)
    const actual = run(...q)
    const tracedResult = traced(...q)
    const consistent = actual === tracedResult && actual === expected(name, q)
    if (!consistent) throw new Error('Inconsistent functional replay')
    const due = performance.now() >= limit
    if (due) finish('exhausted')

    if (!patterns.has(pattern)) patterns.set(pattern, q)
    for (const n of q) {
      page.writeUInt32LE(n, at)
      at += 4
    }
    calls++
    if (at === page.length) {
      pages.push(page)
      page = Buffer.allocUnsafe(width * 8192)
      at = 0
    }
    if (!actual) finish('found', q)
  }
  return fuzzer.startFuzzing(visit, args, () => finish('interrupted')).then(() => finish('stopped')).catch(err => {
    if (err !== done) throw err
  })
}

if (common.length) save({ status: 'prefix', witness: common[0], elapsed: base.prefixMs, calls: 0 })
else if (arm === 'symbolic') symbolic()
else if (arm === 'jazzer') jazzer()
else throw new Error(arm)
