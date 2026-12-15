'use strict'

const assert = require('node:assert/strict')
const { createRequire } = require('node:module')
const adapter = createRequire(require.resolve('../../fast-check-adapter/package.json'))
const fc = adapter('fast-check')
const ts = adapter('typescript')
const { isDenseArray, inDomains } = require('../admission.cjs')
const { read } = require('./fetch.cjs')
const { files } = require('./sources.json')

const domains = [[1, 2147483647], [-2147483648, 2147483647]]
const intervalDomains = [domains[1], domains[1], [0, 3]]
const setupOps = ['Add', 'Add', 'Add', 'Chop', 'Add', 'Add', 'Add', 'Chop', 'Add', 'Add', 'Chop', 'Add']
const queryOps = ['SearchByLengthStartingAt', 'FindOneByLengthStartingAt', 'FindOneWithFilter']
const commandNames = [...new Set([...setupOps, ...queryOps])].map(name => name + 'Command')

const changes = {
  'strict-length': ['TreeCore', 'if (interval.availableLength(startingAt) >= minLength) {',
    'if (interval.availableLength(startingAt) > minLength) {'],
  'prune-exact-fit': ['TreeCore', 'this.maxEnd - startingAt < minLength', 'this.maxEnd - startingAt <= minLength'],
  'skip-tied-child': ['TreeCore', 'right.minStart <= startingAt', 'right.minStart < startingAt'],
  // Reintroduce the ordering error corrected in upstream commit 686140c7.
  'unsorted-after-clip': ['IntervalTree', 'searchByLengthStartingAt(minLength, startingAt).sort(compareIntervals)',
    'searchByLengthStartingAt(minLength, startingAt)'],
}
const edits = Object.keys(changes)

const projection = `export function observe(q0: number, q1: number, a: number, b: number): number {
  const start = a > q1 ? a : q1
  return b - start - q0
}`

// Instrument only the implementation. The array model, assertions and test code
// must not contribute source outcomes. Each condition is evaluated exactly once.
function instrument(name, source) {
  const file = ts.createSourceFile(name + '.ts', source, ts.ScriptTarget.Latest, true)
  const inserts = []
  function visit(node) {
    if (ts.isIfStatement(node)) {
      const { line, character } = file.getLineAndCharacterOfPosition(node.getStart(file))
      const id = name + '.ts:' + (line + 1) + ':' + (character + 1)
      inserts.push([node.expression.getStart(file), 'hit("' + id + '", ('], [node.expression.end, '))'])
    }
    ts.forEachChild(node, visit)
  }
  visit(file)

  for (const [position, value] of inserts.sort((a, b) => b[0] - a[0])) {
    source = source.slice(0, position) + value + source.slice(position)
  }
  return source
}

function expect(actual) {
  return {
    toEqual: expected => assert.deepStrictEqual(actual, expected),
    toBe: expected => assert.strictEqual(actual, expected),
    toBeUndefined: () => assert.strictEqual(actual, undefined),
  }
}

const modules = new Map()
function compile(name, variant, traced) {
  const change = changes[variant]
  const applyChange = change && change[0] === name
  const key = [name, applyChange ? variant : 'original', traced].join('/')
  if (modules.has(key)) return modules.get(key)

  let source = read('upstream/src/' + name + '.ts')
  if (applyChange) {
    const [, before, after] = change
    assert.equal(source.split(before).length, 2)
    source = source.replace(before, after)
  }

  if (name === 'modelCheck.test') {
    source += '\nexport { intervalArbitrary, DATA_POOL, ' + commandNames.join(', ') + ' }\n'
  } else if (traced && ['IntervalTree', 'TreeCore', 'Interval', 'order', 'rangeSubtraction'].includes(name)) {
    source = instrument(name, source)
  }

  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const factory = new Function('exports', 'require', 'hit', outputText)
  modules.set(key, factory)
  return factory
}

const clients = new Map()
function client(variant, traced = false) {
  const key = [variant, traced].join('/')
  if (clients.has(key)) return clients.get(key)
  if (variant !== 'original' && !edits.includes(variant)) throw new Error('Unknown edit ' + variant)

  const instances = new Map()
  let predicate
  let observeState
  let record
  const registration = {
    ...fc,
    property: (arbitrary, body) => ({ arbitrary, body }),
    assert: property => { predicate = property.body },
    modelRun: (setup, commands) => {
      const state = setup()
      observeState(state.real)
      fc.modelRun(() => state, commands)
    },
  }
  const vitest = {
    describe: (label, body) => { if (label === 'model checking') body() },
    it: (label, body) => { if (label === 'intervalTree matches ArrayIntervalCollection behavior') body() },
    expect,
  }

  function load(id) {
    if (id === 'fast-check') return { default: registration }
    if (id === 'vitest') return vitest
    // Neither removal nor hashing belongs to this trace. Fail if either is added.
    if (id === 'pure-rand' || id === './sha256') {
      return new Proxy({}, { get() { throw new Error('Unexpected dependency ' + id) } })
    }

    if (!instances.has(id)) {
      assert.ok(id.startsWith('./'))
      const exports = {}
      instances.set(id, exports)
      compile(id.slice(2), variant, traced)(exports, load, (key, value) => record(key, value))
    }
    return instances.get(id)
  }

  const api = load('./modelCheck.test')
  assert.equal(typeof predicate, 'function')

  function execute(setup, query, hit) {
    const previousObserve = observeState
    const previousHit = record
    let tree
    let observations = []
    record = hit
    observeState = state => { tree = state }

    function* commands() {
      for (const [index, [start, end, payload]] of setup.entries()) {
        const Command = api[setupOps[index] + 'Command']
        yield new Command({ start, end, data: api.DATA_POOL[payload] })
      }

      // Reading the actual tree is a measurement step. Keep its own branches
      // out of the coverage credited to the upstream property.
      record = (_, value) => value
      observations = tree.toArray().map(iv => [iv.start, iv.end])
      record = hit

      for (const op of queryOps) yield new api[op + 'Command'](...query)
    }

    try {
      predicate(commands())
      return { ok: true, observations }
    } catch (error) {
      if (!(error instanceof assert.AssertionError)) throw error
      return { ok: false, observations, failure: error.message }
    } finally {
      observeState = previousObserve
      record = previousHit
    }
  }

  const instance = { ...api, execute }
  clients.set(key, instance)
  return instance
}

function sample(generator) {
  const api = client('original')
  const interval = api.intervalArbitrary.map(iv => [iv.start, iv.end, api.DATA_POOL.indexOf(iv.data)])
  return generator.record({
    setup: generator.tuple(...setupOps.map(() => interval)),
    query: generator.tuple(generator.integer({ min: 1 }), generator.integer()),
  })
}

function validateSetup(setup) {
  const valid = isDenseArray(setup, setupOps.length) &&
    setup.every(row => inDomains(row, intervalDomains) && row[0] < row[1])
  if (!valid) throw new RangeError('Invalid interval trace')
}

function run(setup, query, variant = 'original', hit) {
  validateSetup(setup)
  if (!inDomains(query, domains)) throw new RangeError('Invalid length query')
  return client(variant, Boolean(hit)).execute(setup, query, hit)
}

function aware(setup, query, index, observations) {
  if (!observations.length) return query
  const [a, b] = observations[index % observations.length]
  const round = Math.floor(index / observations.length)
  const starts = [a, Math.floor((a + b) / 2), b - 1, query[1]]
  const start = starts[round % starts.length]
  const delta = [0, -1, 1][Math.floor(round / starts.length) % 3]
  const minLength = Math.max(1, Math.min(domains[0][1], b - Math.max(a, start) + delta))
  return [minLength, start]
}

// Keep upstream command bodies in the full symbolic client. Specialize modelRun
// to the fixed sequence and replace the three used Vitest matchers with checks
// on primitives or canonical arrays of strings.
function commandSource() {
  const source = read('upstream/src/modelCheck.test.ts')
  const file = ts.createSourceFile('modelCheck.test.ts', source, ts.ScriptTarget.Latest, true)
  const names = ['canon', ...commandNames]
  const declarations = file.statements.filter(node => names.includes(node.name?.text))
  assert.equal(declarations.length, names.length)

  const imports = file.statements.filter(node => ts.isImportDeclaration(node) &&
    node.moduleSpecifier.text.startsWith('./'))
  const dataPool = file.statements.find(node => ts.isVariableStatement(node) &&
    node.declarationList.declarations[0].name.text === 'DATA_POOL')

  return [...imports, dataPool, ...declarations].map(node => node.getText(file)).join('\n')
    .replaceAll("from './", "from './upstream/src/")
    .replaceAll(' implements fc.Command<ArrayIntervalCollection, IntervalTree>', '')
}

function full(setup) {
  validateSetup(setup)
  const commands = setup.map(([start, end, data], index) => {
    const value = '{ start: ' + start + ', end: ' + end + ', data: DATA_POOL[' + data + '] }'
    return 'new ' + setupOps[index] + 'Command(' + value + ')'
  })
  for (const op of queryOps) commands.push('new ' + op + 'Command(q0, q1)')

  const steps = commands.map((command, i) => {
    const name = 'cmd' + i
    const guard = setupOps[i] === 'Chop' ? 'if (' + name + '.check(model)) ' : ''
    return '  const ' + name + ' = ' + command + '\n  ' + guard + name + '.run(model, real)'
  })

  return `${commandSource()}

class Matcher {
  constructor(private actual: unknown) {}
  toBe(expected: unknown): void {
    if (!Object.is(this.actual, expected)) throw new Error('toBe')
  }
  toBeUndefined(): void { this.toBe(undefined) }
  toEqual(expected: unknown): void {
    if (Array.isArray(this.actual) && Array.isArray(expected)) {
      if (this.actual.length !== expected.length) throw new Error('array length')
      for (let i = 0; i < expected.length; i++) {
        if (this.actual[i] !== expected[i]) throw new Error('array entry')
      }
    } else this.toBe(expected)
  }
}

function expect(actual: unknown): Matcher { return new Matcher(actual) }

export function property(q0: number, q1: number): boolean {
  const model = new ArrayIntervalCollection()
  const real = new IntervalTree()
${steps.join('\n')}
  return true
}
`
}

module.exports = { sample, validateSetup, run, aware, files, domains, edits, projection, full }
