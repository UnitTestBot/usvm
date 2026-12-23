'use strict'

const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const { join, resolve } = require('node:path')
const { createRequire } = require('node:module')
const { snapshot, digest } = require('./snapshot.cjs')
const adapter = createRequire(require.resolve('../fast-check-adapter/package.json'))
const fc = adapter('fast-check')

// A bounded integration pilot. One fixed setup per case, only the query varies.
// The draw cap deliberately prevents interpreting this as a time-to-coverage study.
const protocol = {
  panel: 'development',
  seed: 806001,
  querySeed: 806002,
  boundarySeed: 806003,
  prefixSize: 4,
  proposalLimit: 256,
  budgetMillis: 18000,
  arms: ['independent', 'boundaries', 'aware', 'full', 'short'],
  cases: {
    queue: {
      initial: 'Empty priority queue and array model. Insert three jobs, dispatch one, add one and clear.',
      precondition: 'Four UTC times on the same day in 1970–2037, day of month 1–28.',
      oracle: 'Compare the head, return values, sizes and final membership with the model.',
      observation: 'First inserted deadline, in Unix seconds.',
    },
    interval: {
      initial: 'Empty tree and array model. Run the fixed twelve add and chop commands.',
      precondition: 'Each interval uses signed int32 endpoints with start < end and payload index 0–3.',
      oracle: 'Run all model checks and the three length queries, including the filtered query.',
      observation: 'First interval in the resulting tree, using its clipped length.',
    },
    histogram: {
      initial: 'Two empty Int32 histograms. Record values and subtract the masked subset.',
      precondition: 'Lowest value 1 or 1000, 20–40 nonnegative safe integers and 40 Boolean flags.',
      oracle: 'Compare percentile and recorded buckets with the original scans.',
      observation: 'First nonempty bucket after subtraction, using cumulative and total counts.',
    },
  },
}

function settings(seed, budgetMillis) {
  assert.ok(Number.isSafeInteger(seed) && seed > 0 && seed < 2147483646)
  assert.ok(Number.isSafeInteger(budgetMillis) && budgetMillis > 0)
  return { ...protocol, seed, querySeed: seed + 1, boundarySeed: seed + 2, budgetMillis }
}

function draw(subject, options = protocol) {
  const { seed, prefixSize, proposalLimit, querySeed } = options
  const [{ setup }] = fc.sample(subject.sample(fc), { seed, numRuns: 1 })
  const independent = subject.domains.map(([min, max]) => fc.noBias(fc.integer({ min, max })))
  const queries = fc.sample(fc.tuple(...independent), { seed: querySeed, numRuns: prefixSize + proposalLimit })
  return { setup, queries }
}

function controls(subject, arm, setup, queries, observations, options = protocol) {
  const rest = queries.slice(options.prefixSize)
  if (arm === 'independent') return rest
  if (arm === 'aware') return rest.map((q, i) => subject.aware(setup, q, i, observations))

  assert.equal(arm, 'boundaries')
  const fields = subject.domains.map(([min, max]) => {
    const points = [min, min + 1, -1, 0, 1, max - 1, max].filter(n => n >= min && n <= max)
    return fc.oneof(fc.integer({ min, max }), fc.constantFrom(...new Set(points)))
  })
  return fc.sample(fc.tuple(...fields), { seed: options.boundarySeed, numRuns: rest.length })
}

function save(file, data) {
  fs.writeFileSync(file, JSON.stringify(data, null, 2) + '\n', { flag: 'wx' })
}

function clientFor(name, arm, subject) {
  if (arm !== 'specialized') return subject

  const { specialized, files = [] } = require('./' + name + '/specialized.cjs')
  return { ...subject, full: specialized, files }
}

function runArm(name, arm, directory, options) {
  // Run each arm in a new process. Start before loading or instrumenting the subject.
  const start = performance.now()
  const deadline = start + options.budgetMillis
  const { replay } = require('./replay.cjs')
  const subject = require('./' + name + '/subject.cjs')
  const { setup, queries } = draw(subject, options)
  const records = []
  function check(query, prediction) {
    const record = replay(subject, { setup, query }, { prediction, deadline })
    const elapsedMillis = performance.now() - start
    if (record.status === 'completed' && elapsedMillis >= options.budgetMillis) {
      record.status = 'late'
      record.outcomes = []
    }
    records.push({ ...record, elapsedMillis })
    return record
  }

  let engine = null
  let status = 'completed'
  try {
    for (const q of queries.slice(0, options.prefixSize)) {
      const result = check(q)
      if (result.status !== 'completed') throw new Error('Incomplete prefix: ' + result.status)
    }

    const observations = records[0].concrete.observations
    const symbolic = ['full', 'short', 'specialized'].includes(arm)
    if (symbolic) {
      const { runSymbolic } = require('./symbolic.cjs')
      if (arm === 'short' && !observations.length) throw new Error('No intermediate observation')
      const observation = arm === 'short' ? { index: 0, values: observations[0] } : null
      const client = clientFor(name, arm, subject)
      const result = runSymbolic({
        name, subject: client, setup, observation, directory, seed: options.seed, proposalLimit: options.proposalLimit,
        deadline, arm,
      })
      const { candidates, ...details } = result
      engine = details
      for (const { query, prediction } of candidates) check(query, prediction)
    } else {
      const proposals = controls(subject, arm, setup, queries, observations, options)
      for (const query of proposals) {
        const checked = check(query)
        if (checked.status === 'skipped') break
      }
    }
  } catch (error) {
    status = 'failed'
    save(join(directory, 'error.json'), { message: error.message, stack: error.stack })
  }

  const elapsedMillis = performance.now() - start
  const identity = snapshot(name)
  save(join(directory, 'run.json'), { identity, arm, seed: options.seed, status, elapsedMillis, engine, records })
}

function runtimeHashes() {
  const { USVM_ENGINE, USVM_RUNTIME, ETS_FRONTEND_DIR, JAVA_HOME } = process.env
  function hashes(folder, extension) {
    const files = fs.readdirSync(folder, { recursive: true }).filter(file => file.endsWith(extension)).sort()
    assert.ok(files.length > 0, 'Missing runtime files in ' + folder)
    return Object.fromEntries(files.map(file => [file, digest(fs.readFileSync(join(folder, file)))]))
  }

  return {
    node: process.version, typescript: adapter('typescript').version, fastCheck: fc.__version,
    java: digest(fs.readFileSync(join(JAVA_HOME, 'bin/java'))),
    engine: hashes(USVM_ENGINE, '.jar'), libraries: hashes(join(USVM_RUNTIME, 'lib'), '.jar'),
    frontend: hashes(join(ETS_FRONTEND_DIR, 'dist'), '.js'),
    declarations: hashes(join(ETS_FRONTEND_DIR, 'dist'), '.d.ts'),
    adapter: hashes(join(USVM_RUNTIME, 'arithmetic/dist/src'), '.js'),
  }
}

function manifest(options, extend) {
  const files = ['pilot.cjs', 'replay.cjs', 'symbolic.cjs', 'score.cjs', 'snapshot.cjs', 'admission.cjs',
    '../fast-check-adapter/package-lock.json']
  const extra = extend ? ['interval', 'histogram'] : []
  for (const name of extra) files.push(name + '/specialized.cjs')
  const code = Object.fromEntries(files.map(file => [file, digest(fs.readFileSync(join(__dirname, file)))]))
  const cases = Object.entries(options.cases).map(([name, definition]) => {
    const identity = snapshot(name)
    const subject = require('./' + name + '/subject.cjs')
    const { setup, queries } = draw(subject, options)
    const arms = extra.includes(name) ? [...options.arms, 'specialized'] : options.arms
    return {
      ...identity, ...definition, arms, setup, domains: subject.domains, prefix: queries.slice(0, options.prefixSize),
      edits: subject.edits, projection: subject.projection,
    }
  })

  return { ...options, cases, code, runtime: runtimeHashes() }
}

function execute(directory, plan) {
  for (const { name, arms } of plan.cases) {
    for (const arm of arms) {
      console.log(plan.seed, name, arm)
      const folder = join(directory, name, arm)
      fs.mkdirSync(folder, { recursive: true })
      try {
        const args = [__filename, '--arm', name, arm, folder, String(plan.budgetMillis), String(plan.seed)]
        execFileSync(process.execPath, args, { stdio: 'inherit' })
      } catch (error) {
        save(join(folder, 'process-error.json'), { message: error.message })
      }
    }
  }
}

function report(directory) {
  // Read the same JSON representation as the saved executions. A fast-check
  // record can have a null prototype, which is not encoded in the protocol.
  const plan = JSON.parse(fs.readFileSync(join(directory, 'protocol.json')))
  const { score } = require('./score.cjs')
  const rows = score(directory, plan)
  save(join(directory, 'results.json'), rows)
  console.table(rows.map(({ name, arm, status, engine, postPrefixCount, addedOutcomes, addedEdits }) =>
    ({ name, arm, status, engine: engine?.status, postPrefixCount, addedBranches: addedOutcomes.length,
      addedEdits: addedEdits.length })))
}

function pilot(directory, extend) {
  assert.notEqual(process.env.INTERVALTREE_DEBUG, '1')
  const seeds = extend ? [806001, 806011, 806021] : [protocol.seed]
  const budget = extend ? 60000 : protocol.budgetMillis
  const trials = seeds.map(seed => {
    const options = settings(seed, budget)
    const folder = extend ? join(directory, String(seed)) : directory
    return { options, folder, plan: manifest(options, extend) }
  })

  // Freeze every setup, seed, arm and implementation before the first trial.
  fs.mkdirSync(directory)
  for (const { folder, plan } of trials) {
    if (extend) fs.mkdirSync(folder)
    save(join(folder, 'protocol.json'), plan)
  }
  for (const { folder, plan } of trials) execute(folder, plan)

  // Edited copies cannot affect any of the generators, even on later seeds.
  for (const { options, folder, plan } of trials) {
    assert.deepEqual(manifest(options, extend), plan, 'Benchmark, driver or runtime changed during the pilot')
    report(folder)
  }
}

if (require.main === module) {
  const [mode, ...args] = process.argv.slice(2)
  if (mode === '--arm') {
    const [name, arm, folder, budget = protocol.budgetMillis, seed = protocol.seed] = args
    runArm(name, arm, resolve(folder), settings(Number(seed), Number(budget)))
  } else if (mode === '--study') pilot(resolve(args[0]), true)
  else if (mode) pilot(resolve(mode), false)
  else throw new Error('Usage: node pilot.cjs [--study] <new output directory>')
}

module.exports = { protocol, draw, controls, settings, clientFor, report }
