'use strict'

const { createHash } = require('node:crypto')
const fs = require('node:fs')
const { join } = require('node:path')

function digest(bytes) {
  return createHash('sha256').update(bytes).digest('hex')
}

function snapshot(name) {
  const known = ['queue', 'interval', 'histogram'].includes(name)
  if (!known) throw new RangeError('Unknown benchmark ' + name)

  const read = file => fs.readFileSync(join(__dirname, name, file))
  const { repository, revision, files, sha256 } = JSON.parse(read('sources.json'))
  const pinned = files.length > 0 && files.every(file => Object.hasOwn(sha256, file))
  if (!pinned) throw new Error('Missing source pins for ' + name)

  // The reference model and original tests are pinned even when excluded from coverage.
  const sources = Object.keys(sha256).sort().map(file => {
    const hash = digest(read(file))
    if (hash !== sha256[file]) throw new Error('Unexpected source hash for ' + name + '/' + file)
    return [file, hash]
  })

  const adapter = ['subject.cjs', 'fetch.cjs', '../admission.cjs'].map(file => [file, digest(read(file))])
  const sourceHash = digest(JSON.stringify(sources))
  const propertyHash = digest(JSON.stringify({ files, adapter }))
  return { name, repository, revision, sourceHash, propertyHash }
}

module.exports = { snapshot, digest }
