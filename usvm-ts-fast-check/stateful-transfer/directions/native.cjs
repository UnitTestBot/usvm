'use strict'

const fs = require('node:fs')
const { join, delimiter, resolve } = require('node:path')
const { spawnSync } = require('node:child_process')
const { digest } = require('../snapshot.cjs')
const { spec, domains } = require('../contrast/cases.cjs')

const mode = { S: 'SYMBOLIC_ONLY', PS: 'SEQUENTIAL', G: 'COVERAGE_FEEDBACK', P: 'PBT_ONLY' }
const write = (f, v) => fs.writeFileSync(f, JSON.stringify(v, null, 2) + '\n', { flag: 'wx' })
const load = path => JSON.parse(fs.readFileSync(path))

function source(name) {
  const inputs = domains[name].map((_, i) => 'q' + i)
  const args = inputs.map(n => n + ': number').join(', ')
  const wrapper = 'import { property as check } from "./subject"\n' +
    'export function property(' + args + '): boolean {\n  return check(' + inputs.join(', ') + ')\n}\n'
  return { 'property.ts': wrapper, 'subject.ts': spec(name).full() }
}

function native({ name, arm, seed, budget, prefix, dir }) {
  const { USVM_RUNTIME, USVM_ENGINE, JAVA_HOME } = process.env
  const start = performance.now()
  const epoch = Date.now()
  const root = join(dir, 'src')
  fs.mkdirSync(root, { recursive: true })
  const sources = []
  for (const [module, body] of Object.entries(source(name))) {
    fs.writeFileSync(join(root, module), body, { flag: 'wx' })
    sources.push({ module, sha256: digest(body) })
  }
  const sequential = arm === 'PS' || arm === 'G'
  const inputs = domains[name].map(([min, max], i) => ({ name: 'q' + i, domain: { kind: 'integer', min, max } }))
  const request = {
    sourceRoot: root, nodeExecutable: process.execPath, mode: mode[arm],
    property: { id: name + '.study', inputs, predicate: { module: 'property.ts', exportName: 'property' } },
    configuration: { seed, numRuns: prefix, timeoutMillis: budget, coverageRequest: { admittedOnly: true },
      inputExportRequest: { sources, maxInvocations: 100000, maxBytes: 67108864, maxArrayElements: 64 } },
    completedInputLimit: arm === 'P' ? 0 : 256, shrinkWitness: false,
    validationReserveMillis: 2000, publicationReserveMillis: 800, solverType: 'YICES', solverTimeoutMillis: 250,
    symbolicTimeoutMillis: budget, useSoftConstraints: true, externalDeadlineEpochMillis: epoch + budget - 150,
  }
  if (sequential) request.pbtAllocationMillis = 5500
  if (arm === 'G') Object.assign(request, {
    statementCoverageFeedback: true, prioritizeNativeReplay: false, skipKnownPbtInputs: false,
  })
  write(join(dir, 'request.json'), request)
  const args = ['-Xmx1350m', '-Dorg.usvm.ts.pbt.fastcheck.runtime=' + join(USVM_RUNTIME, 'arithmetic'),
    '-Djava.io.tmpdir=' + dir, '-cp', join(USVM_ENGINE, '*') + delimiter + join(USVM_RUNTIME, 'lib', '*'),
    'org.usvm.ts.pbt.cli.FastCheckCliKt', 'campaign-file', join(dir, 'request.json'), join(dir, 'campaign.json')]
  const fd = fs.openSync(join(dir, 'stderr'), 'wx')
  const env = { ...process.env, ETS_IR_PROVIDER: 'ts-frontend', TMPDIR: dir }
  const child = spawnSync(join(JAVA_HOME, 'bin/java'), args, { cwd: USVM_RUNTIME, env,
    stdio: ['ignore', 'ignore', fd], timeout: budget + 4000, killSignal: 'SIGKILL' })
  const wall = performance.now() - start
  fs.closeSync(fd)
  const path = join(dir, 'campaign.json')
  const recorded = fs.existsSync(path)
  const result = recorded ? load(path).result : {}
  const info = { name, seed, arm, epoch, wall, code: child.status, signal: child.signal,
    hash: recorded ? digest(fs.readFileSync(path)) : null, stop: result.stop, pbt: result.concrete?.numRuns,
    elapsed: result.elapsedMillis, symbolic: result.symbolic?.status, feedback: !!result.symbolic?.edgeGuidance,
    confirmation: result.confirmation?.status, diagnostic: result.diagnostic }
  write(join(dir, 'clock.json'), info)
  return info
}

if (require.main === module) {
  const [dir, name, arm, seed, budget, prefix] = process.argv.slice(2)
  console.log(native({ dir: resolve(dir), name, arm, seed: +seed, budget: +budget, prefix: +prefix }))
}

module.exports = { native, mode, source, write, load }
