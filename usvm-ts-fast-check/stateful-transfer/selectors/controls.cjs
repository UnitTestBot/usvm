'use strict'

const fs = require('node:fs')
const assert = require('node:assert/strict')
const { join } = require('node:path')
const { observer } = require('../directions/outcomes.cjs')
const { inDomains } = require('../admission.cjs')
const { spec, domains } = require('../contrast/cases.cjs')

const root = process.argv[2]
const programs = new Map()
for (const line of fs.readFileSync(0, 'utf8').trim().split('\n')) {
  const { term, seed, arm, events } = JSON.parse(line)
  const directory = join(root, 'cases', term)
  if (!programs.has(term)) {
    const source = fs.readFileSync(join(directory, 'src/subject.ts'), 'utf8')
    assert.equal(source, spec(term).full())
    programs.set(term, observer(term))
  }

  const program = programs.get(term)
  const prefix = JSON.parse(fs.readFileSync(join(root, 'prefix', term + '-' + seed + '.json')))
  const evaluate = inputs => {
    assert.ok(inDomains(inputs, domains[term]))
    const { mask, value } = program.evaluate(inputs)
    const branches = Array.from({ length: 2 * program.total }, (_, i) => i).filter(i => mask & (1 << i))
    return { inputs, branches, value }
  }
  const batch = prefix.map(evaluate)
  assert.equal(batch.length, 160)
  assert.ok(batch.every(r => r.value))
  const seen = new Set(batch.flatMap(r => r.branches))
  const initial = [...seen].sort((a, b) => a - b)
  const checked = events.map(({ args, outcome }) => {
    const result = evaluate(args)
    assert.equal(result.value ? 'HOLDS' : 'FALSE', outcome)
    result.added = result.branches.filter(b => !seen.has(b))
    result.added.forEach(b => seen.add(b))
    return result
  })

  const all = [...seen].sort((a, b) => a - b)
  const added = all.filter(b => !initial.includes(b))
  console.log(JSON.stringify({ term, seed, arm, initial, events: checked, branches: all, added }))
}
