'use strict'

const assert = require('node:assert/strict')
const fs = require('node:fs')
const { join } = require('node:path')
const test = require('node:test')
const { snapshot } = require('./snapshot.cjs')

test('all local benchmarks have reproducible source and property identities', () => {
  for (const name of ['queue', 'interval', 'histogram']) {
    const { repository, revision } = require('./' + name + '/sources.json')

    const record = snapshot(name)

    assert.equal(record.name, name)
    assert.equal(record.repository, repository)
    assert.equal(record.revision, revision)
    assert.match(record.sourceHash, /^[a-f0-9]{64}$/)
    assert.match(record.propertyHash, /^[a-f0-9]{64}$/)
    assert.deepEqual(snapshot(name), JSON.parse(JSON.stringify(record)))
  }
})

function changeRead(t, file) {
  const read = fs.readFileSync
  t.mock.method(fs, 'readFileSync', (path, ...options) => {
    const bytes = read(path, ...options)
    return path === join(__dirname, file) ? Buffer.concat([bytes, Buffer.from(' ')]) : bytes
  })
}

test('a changed oracle outside the instrumented file list invalidates the snapshot', t => {
  changeRead(t, 'interval/upstream/src/modelCheck.test.ts')

  assert.throws(() => snapshot('interval'), /modelCheck\.test\.ts/)
})

for (const file of ['subject.cjs', 'fetch.cjs']) {
  test('changing ' + file + ' changes only the property identity', t => {
    const original = snapshot('queue')
    changeRead(t, 'queue/' + file)

    const changed = snapshot('queue')

    assert.equal(changed.sourceHash, original.sourceHash)
    assert.notEqual(changed.propertyHash, original.propertyHash)
  })
}
