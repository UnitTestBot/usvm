'use strict'

// Reuse the frozen measurement instrument. Change just the corpus augmentation.
// Full cost of S is charged even though only its first receipt is used here.
const fs = require('node:fs')
const assert = require('node:assert/strict')
const { join, resolve } = require('node:path')
const { spawnSync } = require('node:child_process')
const { digest } = require('../snapshot.cjs')
const { load, write } = require('./native.cjs')

function instrument(base) {
  const target = "if (arm === 'seeded' || entry.value) donated.push(entry.args)"
  const replacement = "if (symbolic.indexOf(entry) === 0) donated.push(entry.args)"
  const main = base.replace(target, replacement)
  assert.notEqual(base, main)
  return main.replace("const duplicates = new Set", [
    "if (arm === 'seeded') {",
    "  const control = prefix(name, seed, plan.prefix + 1)",
    "  assert.deepEqual(control.slice(0, plan.prefix), initial)",
    "  donated.splice(0, donated.length, control.at(-1))",
    "}",
    "const duplicates = new Set",
  ].join('\n'))
}

function collect(root) {
  const base = fs.readFileSync(join(__dirname, 'concrete.cjs'), 'utf8')
  const original = load(join(root, '..', 'concrete', 'plan.json'))
  assert.equal(digest(base), original.code['concrete.cjs'])
  const worker = instrument(base)
  const native = load(join(root, '..', 'native', 'plan.json'))
  const arms = ['F', 'seeded', 'holds']
  const jobs = []
  for (const [i, seed] of native.seeds.entries()) {
    for (const [j, name] of native.names.entries()) {
      const k = (i + j) % arms.length
      for (const arm of arms.slice(k).concat(arms.slice(0, k))) jobs.push({ name, seed, arm })
    }
  }
  const plan = { prefix: original.prefix, jobs, budgets: { F: 2000, holds: 2000, seeded: 2000 },
    legend: { F: '160 fast-check inputs', seeded: '160 plus fast-check #161', holds: '160 plus first S receipt' },
    design: 'Exploratory follow-up. Test residual branch gains before donor saturation. All S costs charged.',
    base: digest(base), instrumented: digest(worker), driver: digest(fs.readFileSync(__filename)) }
  fs.mkdirSync(root)
  write(join(root, 'plan.json'), plan)
  const logs = []
  for (const job of jobs) {
    const { name, seed, arm } = job
    const dir = join(root, name, String(seed), arm)
    fs.mkdirSync(dir, { recursive: true })
    const fd = fs.openSync(join(dir, 'stderr'), 'wx')
    const epoch = Date.now()
    const child = spawnSync(process.execPath, ['-e', worker, 'partial-worker', root, name, String(seed), arm],
      { cwd: __dirname, stdio: ['ignore', 'ignore', fd], timeout: 8000 })
    fs.closeSync(fd)
    const wall = Date.now() - epoch
    assert.equal(child.status, 0)
    const log = { ...job, epoch, wall, status: child.status, hash: digest(fs.readFileSync(join(dir, 'result.json'))) }
    write(join(dir, 'clock.json'), log)
    logs.push(log)
    console.log(name, seed, plan.legend[arm], wall)
  }
  write(join(root, 'finish.json'), { plan: digest(fs.readFileSync(join(root, 'plan.json'))), logs })
}

if (require.main === module) collect(resolve(process.argv[2]))
module.exports = { instrument }
