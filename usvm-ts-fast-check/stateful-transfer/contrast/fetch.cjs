'use strict'

const fs = require('node:fs')
const { join } = require('node:path')

function read(file) {
  if (!['clips.ts', 'events.ts', 'shifts.ts', 'control.ts'].includes(file)) throw new Error('Unknown example')
  return fs.readFileSync(join(__dirname, file), 'utf8')
}

module.exports = { read }
