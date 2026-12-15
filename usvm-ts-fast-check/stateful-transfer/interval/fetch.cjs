'use strict'

const { createHash } = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const { repository, revision, sha256 } = require('./sources.json')

function verify(name, bytes, hashes) {
  const actual = createHash('sha256').update(bytes).digest('hex')
  if (actual !== hashes[name]) throw new Error('Unexpected source hash for ' + name)
}

function read(name, hashes = sha256) {
  const bytes = fs.readFileSync(path.join(__dirname, name))
  verify(name, bytes, hashes)
  return bytes.toString('utf8')
}

async function download(hashes) {
  for (const name of Object.keys(hashes)) {
    const target = path.join(__dirname, name)
    if (fs.existsSync(target)) {
      read(name, hashes)
      continue
    }

    const suffix = name.startsWith('upstream/history/')
      ? name.slice('upstream/history/'.length)
      : revision + '/' + name.slice('upstream/'.length)
    const url = ['https://raw.githubusercontent.com', repository, suffix].join('/')
    const response = await fetch(url, { signal: AbortSignal.timeout(30000) })
    if (!response.ok) throw new Error(url + ' returned ' + response.status)
    const bytes = Buffer.from(await response.arrayBuffer())
    verify(name, bytes, hashes)

    fs.mkdirSync(path.dirname(target), { recursive: true })
    fs.writeFileSync(target, bytes, { flag: 'wx' })
  }
}

async function main() {
  await download(sha256)
  if (process.argv.includes('--history')) await download(require('./history.json').sha256)
}

if (require.main === module) main().catch(error => {
  console.error(error)
  process.exitCode = 1
})

module.exports = { read }
