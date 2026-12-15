'use strict'

const assert = require('node:assert/strict')
const { ts, executable, expected } = require('../contrast/support.cjs')
const { spec } = require('../contrast/cases.cjs')

// Classify from the original if expressions, preserving short circuit and else-if.
function observer(name) {
  const source = spec(name).full()
  const choices = []
  const tagged = source.replace(/\bif \(([^()]+)\)/g, (_, condition) => {
    const id = choices.push(condition) - 1
    return 'if (hit(' + id + ', ' + condition + '))'
  })
  const event = name === 'events' || name === 'control'
  const total = event ? 5 : 4
  assert.equal(choices.length, total)

  let mask = 0
  const hit = (i, b) => {
    mask |= 1 << (2 * i + Number(b))
    return b
  }
  const api = {}
  const compiled = ts.transpileModule(tagged, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    reportDiagnostics: true,
  })
  assert.deepEqual(compiled.diagnostics, [])
  new Function('exports', 'hit', compiled.outputText)(api, hit)
  const { run } = executable(name)
  function evaluate(args) {
    mask = 0
    const value = run(...args)
    const taggedResult = api.property(...args)
    const ok = taggedResult === value && value === expected(name, args)
    if (!ok) throw new Error('Inconsistent property result')
    return { mask, value }
  }
  return { choices, evaluate, total, full: (1 << (2 * total)) - 1 }
}

module.exports = { observer }
