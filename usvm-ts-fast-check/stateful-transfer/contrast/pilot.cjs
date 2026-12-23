'use strict'

const { mkdirSync, writeFileSync } = require('node:fs')
const { join } = require('node:path')
const { spec } = require('./cases.cjs')
const { runSymbolic } = require('../symbolic.cjs')
const [root, ...examples] = process.argv.slice(2)
for (const name of examples) {
  const directory = join(root, name)
  mkdirSync(directory, { recursive: true })
  const start = performance.now()
  const result = runSymbolic({ directory, name: 'contrast', subject: spec(name), setup: [], observation: null,
    seed: 806200, deadline: start + 16000, proposalLimit: 512, arm: 'full' })
  const elapsed = performance.now() - start
  writeFileSync(join(directory, 'pilot.json'), JSON.stringify({ ...result, elapsed }, null, 2))
  console.log(name, elapsed, JSON.stringify(result))
}
