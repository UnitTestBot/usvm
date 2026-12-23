'use strict'

// Supplementary diagnostic, outside the frozen comparison. A false client result
// rejects a proposed law. Use the original StepMap to check every generated input.
const fs = require('node:fs')
const { join, resolve } = require('node:path')
const assert = require('node:assert/strict')
const { compile, load } = require('./kit.cjs')
const { runSymbolic, verifyCampaign, convert } = require('../symbolic.cjs')
const { inDomains } = require('../admission.cjs')

const subject = load('editor')
const source = subject.sources['upstream/subject.ts']
const signature = subject.domains.map((_, index) => 'q' + index + ': number').join(', ')
const head = `import { StepMap } from "./upstream/subject"

export function property(${signature}): boolean {
  const a = q0 * 80 + q1
  const b = a + q2 + q4
  const edit = new StepMap([a, q2, q3, b, q3, q2])
  const shifted = edit.map(q5, 1)
  const original = edit.invert().map(shifted, 1)
`
const programs = {
  naive: head + '  return original === q5\n}',
  guarded: head + '  return (original === q5) === !edit.mapResult(q5, 1).deletedAcross\n}',
  geometry: head + `  const insideFirst = a < q5 && q5 < a + q2
  const insideSecond = b < q5 && q5 < b + q3
  return (original === q5) === !(insideFirst || insideSecond)
}`,
  complete: subject.full,
}
const [mode, output, which] = process.argv.slice(2)
const dir = resolve(output, which)
const full = programs[which]
assert.ok(full)
assert.equal(source.split('Math.pow(2, 16)').length, 2)
const folded = source.replace('Math.pow(2, 16)', '65536')
const inline = folded + '\n' + full.replace('import { StepMap } from "./upstream/subject"', '')
const check = compile({ ...subject, full })
const specialized = compile({ ...subject, full: inline })
const reference = compile(subject)

function run() {
  fs.mkdirSync(dir, { recursive: true })
  const client = { domains: subject.domains, validateSetup: () => {}, files: [], full: () => inline }
  return runSymbolic({ name: 'editor', arm: 'full', subject: client, setup: [], observation: null,
    seed: 806131, deadline: performance.now() + 36000, proposalLimit: 512, directory: dir })
}

function read() {
  const request = JSON.parse(fs.readFileSync(join(dir, 'request.json')))
  const artifact = JSON.parse(fs.readFileSync(join(dir, 'campaign.json')))
  assert.equal(request.sourceRoot, artifact.metadata.sourceRoot)
  request.sourceRoot = artifact.metadata.sourceRoot = join(dir, 'src')
  verifyCampaign(request, artifact)
  assert.equal(fs.readFileSync(join(dir, 'src/property.ts'), 'utf8'), inline)
  return convert(artifact, null, 'full')
}

const result = mode === 'run' ? run() : read()
const records = result.candidates.map(({ query, prediction }) => {
  assert.ok(inDomains(query, subject.domains))
  const { ok } = check(query)
  assert.equal(specialized(query).ok, ok)
  return { query, ok, prediction: prediction.expectedOutcome, agrees: prediction.expected === ok,
    recovered: reference(query).ok }
})

const summary = { which, status: result.status, stop: result.stop, unresolved: result.unresolvedHardQueries,
  omitted: result.omitted, diagnostics: result.diagnostics, records }
const filename = join(dir, 'analysis.json')
if (mode === 'run') fs.writeFileSync(filename, JSON.stringify(summary, null, 2) + '\n', { flag: 'wx' })
else assert.deepEqual(JSON.parse(JSON.stringify(summary)), JSON.parse(fs.readFileSync(filename)))
console.log(JSON.stringify({ ...summary, records: records.length, rejectedLaw: records.filter(r => !r.ok).length,
  disagreements: records.filter(r => !r.agrees).length }))
