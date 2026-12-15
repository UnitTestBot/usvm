'use strict'

const fs = require('node:fs')
const { join } = require('node:path')
const { digest } = require('../snapshot.cjs')
const { sha256 } = require('./sources.json')

function read(file) {
  if (!Object.hasOwn(sha256, file)) throw new RangeError('Unknown editor source')
  const bytes = fs.readFileSync(join(__dirname, file))
  if (digest(bytes) !== sha256[file]) throw new Error('Different editor source')
  return bytes.toString('utf8')
}

module.exports = { read }
