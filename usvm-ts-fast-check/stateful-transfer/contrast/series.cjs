'use strict'

const fs = require('node:fs')
const { join, resolve } = require('node:path')
const { spawnSync } = require('node:child_process')
const assert = require('node:assert/strict')
const { spec, domains } = require('./cases.cjs')
const { digest, write, fc, ts } = require('./support.cjs')

const seeds = [806211, 806221, 806231, 806241, 806251]
const order = ['events', 'shifts', 'clips', 'control']

const sha = file => digest(fs.readFileSync(file))
function freeze(root) {
  const names = ['series.cjs', 'trial.cjs', 'support.cjs', 'cases.cjs', 'fetch.cjs', '../symbolic.cjs',
    '../snapshot.cjs', '../admission.cjs', '../../fast-check-adapter/package-lock.json']
  const files = Object.fromEntries(names.map(f => [f, sha(join(__dirname, f))]))
  const cases = Object.fromEntries(order.map(n => [n, { domains: domains[n], hash: digest(spec(n).full()) }]))
  const dir = join(root, '..', 'package')
  const filesJazzer = ['package.json', 'dist/addon.js', 'dist/coverage.js', 'dist/fuzzer.js', 'dist/trace.js',
    'prebuilds/fuzzer-' + process.platform + '-' + process.arch + '.node']
  const jazzer = Object.fromEntries(filesJazzer.map(f => [f, sha(join(dir, f))]))
  const runtime = require(join(root, '..', 'runtime.json'))
  const verify = (directory, entries) => {
    for (const [file, hash] of Object.entries(entries)) assert.equal(sha(join(directory, file)), hash)
  }
  const { USVM_ENGINE, USVM_RUNTIME, ETS_FRONTEND_DIR, JAVA_HOME } = process.env
  verify(USVM_ENGINE, runtime.engine)
  verify(join(USVM_RUNTIME, 'lib'), runtime.libraries)
  verify(join(USVM_RUNTIME, 'arithmetic/dist/src'), runtime.adapter)
  verify(join(ETS_FRONTEND_DIR, 'dist'), runtime.frontend)
  verify(join(ETS_FRONTEND_DIR, 'dist'), runtime.declarations)
  assert.equal(sha(join(JAVA_HOME, 'bin/java')), runtime.java)
  return { seeds, order, prefix: 10000, corpusSize: 128, budget: 12000, cases, files, jazzer,
    node: process.version, ts: ts.version, fc: fc.__version, runtime, solver: 'YICES', solverTimeoutMillis: 250 }
}

function main(root) {
  const plan = freeze(root)
  fs.mkdirSync(root)
  write(join(root, 'plan.json'), plan)
  const logs = []
  for (const [i, seed] of seeds.entries()) {
    for (const [j, name] of order.entries()) {
      const arms = ['symbolic', 'jazzer']
      if ((i + j) % 2) arms.reverse()
      for (const arm of arms) {
        const dir = join(root, String(seed), name, arm)
        fs.mkdirSync(dir, { recursive: true })
        const fd = fs.openSync(join(dir, 'process.log'), 'wx')
        const started = new Date().toISOString()
        const child = spawnSync(process.execPath, [join(__dirname, 'trial.cjs'), root, name, String(seed), arm],
          { cwd: dir, stdio: ['ignore', fd, fd], timeout: plan.budget + 12000 })
        fs.closeSync(fd)
        const log = { started, seed, name, arm, code: child.status, signal: child.signal }
        const path = join(dir, 'result.json')
        if (child.status === 0 && fs.existsSync(path)) {
          const { elapsed, status, calls, witness } = require(path)
          Object.assign(log, { elapsed, status, calls, witness })
        } else log.status = 'failed'
        logs.push(log)
        console.log(JSON.stringify(log))
      }
    }
  }
  assert.deepEqual(plan, freeze(root))
  write(join(root, 'finish.json'), { plan: sha(join(root, 'plan.json')), logs })
}

if (require.main === module) main(resolve(process.argv[2]))
module.exports = { freeze }
