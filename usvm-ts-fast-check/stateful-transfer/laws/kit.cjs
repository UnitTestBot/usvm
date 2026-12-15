'use strict'

const fs = require('node:fs')
const assert = require('node:assert/strict')
const { join, posix } = require('node:path')
const { createRequire } = require('node:module')
const dependency = createRequire(require.resolve('../../fast-check-adapter/package.json'))
const ts = dependency('typescript')
const fc = dependency('fast-check')
const { inDomains } = require('../admission.cjs')
const { digest } = require('../snapshot.cjs')

const names = ['editor', 'queue', 'interval', 'histogram']

function load(name) {
  assert.ok(names.includes(name))
  const spec = require('./' + name + '.cjs')
  const { files, repository, revision } = require('../' + name + '/sources.json')
  const { read } = require('../' + name + '/fetch.cjs')
  const domains = spec.parameters.map(([, min, max]) => [min, max])
  const sources = Object.fromEntries(files.map(file => [file, read(file)]))
  return { ...spec, name, repository, revision, domains, files, sources }
}

function instrument(file, source) {
  const tree = ts.createSourceFile(file, source, ts.ScriptTarget.Latest, true)
  const insertions = []
  function visit(node) {
    if (ts.isIfStatement(node)) {
      const { line, character } = tree.getLineAndCharacterOfPosition(node.getStart(tree))
      const id = file + ':' + (line + 1) + ':' + (character + 1)
      insertions.push([node.expression.getStart(tree), 'trace("' + id + '", ('], [node.expression.end, '))'])
    }
    ts.forEachChild(node, visit)
  }
  visit(tree)

  for (const [at, text] of insertions.sort((a, b) => b[0] - a[0])) {
    source = source.slice(0, at) + text + source.slice(at)
  }
  return source
}

function compile(spec, { traced = false, short = false, edit = null } = {}) {
  const programs = { ...spec.sources, 'property.ts': short ? spec.short : spec.full }
  if (edit) {
    assert.ok(!short && !traced)
    const { file, before, after } = edit
    assert.ok(spec.files.includes(file))
    assert.equal(programs[file].split(before).length, 2, edit.id)
    programs[file] = programs[file].replace(before, () => after)
  }

  const modules = new Map()
  const yes = new Set()
  const no = new Set()
  function trace(id, value) {
    const seen = value ? yes : no
    seen.add(id)
    return value
  }

  function link(file) {
    if (modules.has(file)) return modules.get(file)
    assert.ok(Object.hasOwn(programs, file), file)
    let source = programs[file]
    if (traced && file !== 'property.ts') source = instrument(file, source)
    const result = ts.transpileModule(source, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
      fileName: file, reportDiagnostics: true,
    })
    assert.deepEqual(result.diagnostics, [])
    const api = {}
    modules.set(file, api)

    function resolve(id) {
      const unusedHash = file === 'upstream/src/sha256.ts' &&
        ['@noble/hashes/sha256.js', '@noble/hashes/utils.js'].includes(id)
      if (unusedHash) return new Proxy({}, { get() { throw new Error('Unexpected hash') } })
      assert.ok(id.startsWith('./'))
      return link(posix.join(posix.dirname(file), id + '.ts'))
    }
    new Function('exports', 'require', 'trace', result.outputText)(api, resolve, trace)
    return api
  }

  const { property } = link('property.ts')
  assert.equal(typeof property, 'function')
  if (edit) assert.ok(modules.has(edit.file))

  return query => {
    yes.clear()
    no.clear()
    const ok = property(...query)
    assert.equal(typeof ok, 'boolean')
    const outcomes = traced
      ? [...Array.from(yes, id => id + ':true'), ...Array.from(no, id => id + ':false')].sort()
      : []
    return { ok, outcomes }
  }
}

function engine(spec) {
  const original = compile(spec)
  const traced = compile(spec, { traced: true })
  const intermediate = compile(spec, { short: true })

  return (query, arm, prediction = null) => {
    if (!inDomains(query, spec.domains)) return { query, prediction, status: 'rejected', outcomes: [] }
    try {
      const { ok } = original(query)
      const measured = traced(query)
      if (ok !== measured.ok) return { query, prediction, status: 'inconsistent', outcomes: [] }
      const matched = !intermediate(query).ok
      const actual = arm === 'short' ? !matched : ok
      const definite = prediction === 'HOLDS' || prediction === 'FALSE'
      const agrees = definite ? actual === (prediction === 'HOLDS') : null
      return { query, prediction, status: 'completed', ok, matched, agrees, outcomes: measured.outcomes }
    } catch (error) {
      return { query, prediction, status: 'error', error: error.message, outcomes: [] }
    }
  }
}

function stream(spec, seed, count, edges = false) {
  const inputs = spec.domains.map(([min, max]) => {
    if (!edges) return fc.noBias(fc.integer({ min, max }))
    const candidates = [min, min + 1, -1, 0, 1, max - 1, max].filter(n => min <= n && n <= max)
    return fc.oneof(fc.integer({ min, max }), fc.constantFrom(...new Set(candidates)))
  })
  return fc.sample(fc.tuple(...inputs), { seed, numRuns: count })
}

function proposals(spec, seed, count, arm) {
  if (arm === 'boundaries') return stream(spec, seed + 2, count, true)
  const queries = stream(spec, seed + 1, count)
  if (arm === 'independent') return queries
  assert.equal(arm, 'aware')
  return queries.map((q, i) => spec.aware(q, i))
}

function identity(spec) {
  const { name, title, law, repository, revision, parameters, edits, short, full } = spec
  const sources = Object.fromEntries(spec.files.map(file => [file, digest(spec.sources[file])]))
  const hash = digest(fs.readFileSync(join(__dirname, name + '.cjs')))
  return { name, title, law, repository, revision, parameters, sources, hash, short, full, edits }
}

module.exports = { names, load, compile, engine, stream, proposals, identity, fc, ts }
