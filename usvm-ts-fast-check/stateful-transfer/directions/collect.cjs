'use strict'

const { join, resolve } = require('node:path')
const fs = require('node:fs')
const { execFileSync } = require('node:child_process')
const assert = require('node:assert/strict')
const { native, source, write, load } = require('./native.cjs')
const { domains } = require('../contrast/cases.cjs')
const { digest } = require('../snapshot.cjs')

const names = ['events', 'shifts', 'clips', 'control']
const seeds = [806311, 806321, 806331]
const arms = ['S', 'PS', 'G']
const hash = path => digest(fs.readFileSync(path))

function schedule() {
  const jobs = []
  for (const [i, seed] of seeds.entries()) {
    for (const [j, original] of names.entries()) {
      const name = names[(j + i) % names.length]
      const k = (i + names.indexOf(name)) % arms.length
      for (const arm of arms.slice(k).concat(arms.slice(0, k))) jobs.push({ name, seed, arm })
    }
  }
  return jobs
}

function freeze(root) {
  const files = ['collect.cjs', 'native.cjs', '../snapshot.cjs', '../contrast/fetch.cjs', '../contrast/cases.cjs']
  const code = Object.fromEntries(files.map(f => [f, hash(join(__dirname, f))]))
  const programs = Object.fromEntries(names.map(n => [n, source(n)]))
  const { USVM_ENGINE, USVM_RUNTIME, JAVA_HOME, ETS_FRONTEND_DIR } = process.env
  const runtime = load(join(root, '..', 'runtime.json'))
  const check = (dir, entries) => {
    for (const [file, expected] of Object.entries(entries)) assert.equal(hash(join(dir, file)), expected)
  }
  check(USVM_ENGINE, runtime.engine)
  check(join(USVM_RUNTIME, 'lib'), runtime.libraries)
  check(join(USVM_RUNTIME, 'arithmetic/dist/src'), runtime.adapter)
  check(join(ETS_FRONTEND_DIR, 'dist'), runtime.frontend)
  check(join(ETS_FRONTEND_DIR, 'dist'), runtime.declarations)
  assert.equal(hash(join(JAVA_HOME, 'bin/java')), runtime.java)

  return { names, seeds, arms, domains, runtime, node: process.version, jobs: schedule(), programs, code,
    budget: 15000, prefix: 160, checkpoints: [1000, 3000, 5000, 7500, 10000, 12000, 15000],
    outcomes: 'Each direction of each original if. Exclude wrapper, individual operands and final Boolean.',
    secondary: 'Feasible combinations of equality results, and first confirmed false, separately.',
    reverse: 'After S, compare two seconds of fresh fast-check and Jazzer, with and without confirmed S inputs. Count replays separately.',
    baseline: 'Independent fast-check with Jazzer and fast-check alone, through common budget or full saturation.',
    clock: 'At native confirmation plus all wall time outside the engine as conservative upper bound. PBT available as batch.' }
}

function loadSample() {
  const table = execFileSync('ps', ['-Ao', 'pcpu=,comm='], { encoding: 'utf8' })
  return table.split('\n').filter(line => /\/(java|node|gradle|clang|kotlinc)$/.test(line))
    .map(line => ({ cpu: parseFloat(line), name: line.split('/').at(-1) })).filter(row => row.cpu >= 8)
}

const root = resolve(process.argv[2])
const plan = freeze(root)
fs.mkdirSync(root)
write(join(root, 'plan.json'), plan)
const logs = []
for (const job of plan.jobs) {
  const dir = join(root, job.name, String(job.seed), job.arm)
  const before = loadSample()
  const info = native({ ...job, budget: plan.budget, prefix: plan.prefix, dir })
  const after = loadSample()
  logs.push({ ...info, before, after })
  console.log(JSON.stringify(logs.at(-1)))
}
assert.deepEqual(plan, freeze(root))
write(join(root, 'finish.json'), { plan: hash(join(root, 'plan.json')), logs })
