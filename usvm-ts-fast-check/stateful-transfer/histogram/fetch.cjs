'use strict'

const { createHash } = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const { repository, revision, sha256 } = require('./sources.json')

function verify(name, bytes) {
  const actual = createHash('sha256').update(bytes).digest('hex')
  if (actual !== sha256[name]) throw new Error('Unexpected source hash for ' + name)
}

function read(name) {
  const bytes = fs.readFileSync(path.join(__dirname, name))
  verify(name, bytes)
  return bytes.toString('utf8')
}

async function download() {
  for (const name of Object.keys(sha256)) {
    const target = path.join(__dirname, name)
    if (fs.existsSync(target)) {
      read(name)
      continue
    }

    const url = ['https://raw.githubusercontent.com', repository, revision, name.slice('upstream/'.length)].join('/')
    const response = await fetch(url, { signal: AbortSignal.timeout(30000) })
    if (!response.ok) throw new Error(url + ' returned ' + response.status)
    const bytes = Buffer.from(await response.arrayBuffer())
    verify(name, bytes)

    fs.mkdirSync(path.dirname(target), { recursive: true })
    fs.writeFileSync(target, bytes, { flag: 'wx' })
  }
}

if (require.main === module) download().catch(error => {
  console.error(error)
  process.exitCode = 1
})

module.exports = { read }
