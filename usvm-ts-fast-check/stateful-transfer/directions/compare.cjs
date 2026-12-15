'use strict'

const fs = require('node:fs')
const { join, resolve } = require('node:path')
const { spawnSync } = require('node:child_process')
const assert = require('node:assert/strict')
const { write, load } = require('./native.cjs')
const { digest } = require('../snapshot.cjs')
const { fc, ts } = require('../contrast/support.cjs')

const root = resolve(process.argv[2])
const base = join(root, '..', 'native', 'plan.json')
const plan = load(base)
const arms = ['P', 'F', 'holds', 'seeded']
const jobs = []
for (const [i, seed] of plan.seeds.entries()) {
  for (let j = 0; j < plan.names.length; j++) {
    const name = plan.names[(j + i) % plan.names.length]
    const k = (j + i * 2) % arms.length
    for (const arm of arms.slice(k).concat(arms.slice(0, k))) jobs.push({ name, seed, arm })
  }
}
const files = ['compare.cjs', 'concrete.cjs', 'outcomes.cjs', 'decode.cjs', '../contrast/support.cjs', '../admission.cjs']
const hash = path => digest(fs.readFileSync(path))
const hashes = () => Object.fromEntries(files.map(f => [f, hash(join(__dirname, f))]))
const code = hashes()
const recipe = {
  prefix: plan.prefix, native: hash(base), code, node: process.version, fc: fc.__version, ts: ts.version,
  jazzer: hash(join(root, '..', 'jazzer.js-fuzzer-4.0.0.tgz')),
  budgets: { P: plan.budget, F: plan.budget, holds: 2000, seeded: 2000 }, jobs,
  rule: 'Use F at 2 seconds as the fresh control. holds donates only passing S inputs. seeded donates all S inputs. Exclude the prefix and all donor inputs from mutations. Count outcomes at return from Node. Stop after all masks from fresh draws or mutations, or at deadline.',
}
assert.equal(plan.node, process.version)
fs.mkdirSync(root)
write(join(root, 'plan.json'), recipe)
const logs = []
for (const job of jobs) {
  const { name, seed, arm } = job
  const dir = join(root, name, String(seed), arm)
  fs.mkdirSync(dir, { recursive: true })
  const fd = fs.openSync(join(dir, 'stderr'), 'wx')
  const epoch = Date.now()
  const child = spawnSync(process.execPath, [join(__dirname, 'concrete.cjs'), root, name, String(seed), arm],
    { stdio: ['ignore', 'ignore', fd], timeout: recipe.budgets[arm] + 6000 })
  fs.closeSync(fd)
  const wall = Date.now() - epoch
  const file = join(dir, 'result.json')
  const log = { ...job, epoch, wall, status: child.status, signal: child.signal, hash: fs.existsSync(file) ? hash(file) : null }
  write(join(dir, 'clock.json'), log)
  console.log(JSON.stringify(log))
  logs.push(log)
}
assert.deepEqual(hashes(), code)
write(join(root, 'finish.json'), { plan: hash(join(root, 'plan.json')), logs })
