'use strict'

const assert = require('node:assert/strict')
const fs = require('node:fs')
const { join, resolve } = require('node:path')
const { execFileSync } = require('node:child_process')
const { digest } = require('../snapshot.cjs')

const settings = {
  panel: 'development', seeds: [806101, 806111, 806121],
  prefix: 8, count: 512, budget: 24000,
  arms: ['independent', 'boundaries', 'aware', 'short', 'full'],
}

const write = (file, data) => fs.writeFileSync(file, JSON.stringify(data) + '\n', { flag: 'wx' })
const hash = path => digest(fs.readFileSync(path))

function runtime() {
  const { JAVA_HOME, USVM_ENGINE, USVM_RUNTIME, ETS_FRONTEND_DIR } = process.env
  function hashes(dir, suffix) {
    const files = fs.readdirSync(dir, { recursive: true }).filter(f => f.endsWith(suffix)).sort()
    assert.ok(files.length)
    return Object.fromEntries(files.map(f => [f, hash(join(dir, f))]))
  }
  return {
    java: hash(join(JAVA_HOME, 'bin/java')), engine: hashes(USVM_ENGINE, '.jar'),
    libraries: hashes(join(USVM_RUNTIME, 'lib'), '.jar'), frontend: hashes(join(ETS_FRONTEND_DIR, 'dist'), '.js'),
    declarations: hashes(join(ETS_FRONTEND_DIR, 'dist'), '.d.ts'),
    adapter: hashes(join(USVM_RUNTIME, 'arithmetic/dist/src'), '.js'),
  }
}

function freeze() {
  const kit = require('./kit.cjs')
  const files = ['study.cjs', 'kit.cjs', '../snapshot.cjs', '../admission.cjs', '../symbolic.cjs',
    '../../fast-check-adapter/package-lock.json']
  for (const name of kit.names) files.push('../' + name + '/fetch.cjs', '../' + name + '/sources.json')
  const code = Object.fromEntries(files.map(f => [f, hash(join(__dirname, f))]))
  const cases = kit.names.map(name => {
    const spec = kit.load(name)
    const initial = settings.seeds.map(seed => kit.stream(spec, seed, settings.prefix))
    return { ...kit.identity(spec), initial }
  })
  return { ...settings, cases, code, node: process.version, ts: kit.ts.version, fc: kit.fc.__version }
}

function trial(dir, name, seed, arm) {
  const start = performance.now()
  const deadline = start + settings.budget
  const kit = require('./kit.cjs')
  const spec = kit.load(name)
  const check = kit.engine(spec)
  const records = []
  const save = (query, prediction) => {
    const record = check(query, arm, prediction)
    const ms = performance.now() - start
    if (ms >= settings.budget) {
      record.status = 'late'
      record.outcomes = []
    }
    records.push({ ...record, ms })
  }
  for (const q of kit.stream(spec, seed, settings.prefix)) save(q)
  assert.ok(records.every(r => r.status === 'completed' && r.ok))

  let campaign = null
  const symbolic = arm === 'full' || arm === 'short'
  if (symbolic) {
    const { runSymbolic } = require('../symbolic.cjs')
    // Both predicates are standalone TS exports. "relation" has its own truth value
    // and the false outcome denotes a match, never a failure of the full property.
    const subject = {
      domains: spec.domains, files: arm === 'full' ? spec.files : [],
      full: () => spec[arm], validateSetup: setup => assert.deepEqual(setup, []),
    }
    const result = runSymbolic({
      directory: dir, name, subject, seed, setup: [], observation: null,
      arm: arm === 'full' ? 'full' : 'relation', deadline, proposalLimit: settings.count,
    })
    const { candidates, ...details } = result
    campaign = details
    for (const { query, prediction } of candidates) save(query, prediction.expectedOutcome)
  } else {
    for (const query of kit.proposals(spec, seed, settings.count, arm)) {
      if (performance.now() >= deadline) break
      save(query)
    }
  }

  const elapsed = performance.now() - start
  write(join(dir, 'run.json'), { name, seed, arm, elapsed, campaign, records })
}

function main(root) {
  fs.mkdirSync(root)
  const plan = { ...freeze(), runtime: runtime() }
  write(join(root, 'plan.json'), plan)
  for (const [i, seed] of settings.seeds.entries()) {
    for (const { name } of plan.cases) {
      const arms = settings.arms.slice(i).concat(settings.arms.slice(0, i))
      for (const arm of arms) {
        const dir = join(root, String(seed), name, arm)
        fs.mkdirSync(dir, { recursive: true })
        console.log(new Date().toISOString(), seed, name, arm)
        try {
          execFileSync(process.execPath, [__filename, dir, name, String(seed), arm], { stdio: 'inherit' })
        } catch (error) {
          write(join(dir, 'failed.json'), { message: error.message })
        }
      }
    }
  }
  assert.deepEqual({ ...freeze(), runtime: runtime() }, plan)
  write(join(root, 'finish.json'), { plan: hash(join(root, 'plan.json')) })
}

if (require.main === module) {
  const [folder, name, seed, arm] = process.argv.slice(2)
  if (name) trial(resolve(folder), name, Number(seed), arm)
  else main(resolve(folder))
}

module.exports = { freeze, settings }
