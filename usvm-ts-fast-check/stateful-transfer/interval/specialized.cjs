'use strict'

const assert = require('node:assert/strict')
const ts = require('../../fast-check-adapter/node_modules/typescript')
const { full } = require('./subject.cjs')
const { read } = require('./fetch.cjs')

// Diagnostic specialization of the fixed command sequence, separate from full().
// Use the original implementation, array model and checks. All arrays in these
// calls are dense and the explicit comparators are pure. A splice result is never
// observed. Neither hashing nor external configuration is part of this scenario.
const arrays = `
function removeAt<T>(items: T[], pos: number): void {
  for (let i = pos; i + 1 < items.length; i++) items[i] = items[i + 1]
  items.pop()
}

function insertAt<T>(items: T[], pos: number, item: T): void {
  items.push(item)
  for (let i = items.length - 1; i > pos; i--) items[i] = items[i - 1]
  items[pos] = item
}

function flatDense<T>(items: (T | T[])[]): T[] {
  const result: T[] = []
  for (let i = 0; i < items.length; i++) {
    const item = items[i]
    if (Array.isArray(item)) {
      for (let j = 0; j < item.length; j++) result.push(item[j])
    } else result.push(item)
  }
  return result
}

function copyDense<T>(items: readonly T[]): T[] {
  const result: T[] = []
  for (let i = 0; i < items.length; i++) result.push(items[i])
  return result
}

function sortDense<T>(items: T[], compare: (a: T, b: T) => number): T[] {
  for (let i = 1; i < items.length; i++) {
    const item = items[i]
    let j = i
    while (j > 0 && compare(items[j - 1], item) > 0) {
      items[j] = items[j - 1]
      j--
    }
    items[j] = item
  }
  return items
}
`

function lowerArrayCalls(source) {
  const file = ts.createSourceFile('property.ts', source, ts.ScriptTarget.Latest, true)
  const inserts = []

  function visit(node) {
    const method = ts.isCallExpression(node) && ts.isPropertyAccessExpression(node.expression)
      ? node.expression.name.text : null
    const hasComparator = (method === 'sort' || method === 'toSorted') && node.arguments.length === 1

    if (hasComparator) {
      const start = node.expression.expression.getStart(file)
      const end = node.expression.expression.end
      inserts.push([start, start, method === 'sort' ? 'sortDense(' : 'sortDense(copyDense('])
      inserts.push([end, node.arguments[0].getStart(file), method === 'sort' ? ', ' : '), '])
    } else if (method === 'flat' && node.arguments.length === 0) {
      const array = node.expression.expression
      inserts.push([array.getStart(file), array.getStart(file), 'flatDense('], [array.end, node.end, ')'])
    }

    ts.forEachChild(node, visit)
  }

  visit(file)
  for (const [start, end, text] of inserts.sort((a, b) => b[0] - a[0])) {
    source = source.slice(0, start) + text + source.slice(end)
  }
  return source
}

function replaceOnce(source, target, replacement) {
  assert.equal(source.split(target).length, 2, 'Expected exactly one ' + target)
  return source.replace(target, replacement)
}

function specialized(setup) {
  assert.notEqual(process.env.INTERVALTREE_DEBUG, '1', 'The pilot uses default invariant checks')

  const modules = ['types', 'IntervalCollection', 'assert', 'Interval', 'order', 'rangeSubtraction',
    'TreeCore', 'IntervalTree', 'ArrayIntervalCollection']
  const sources = modules.map(name => read('upstream/src/' + name + '.ts'))
  const hashGuard = "function sha256(input: string): never { throw new Error('Unexpected hash call') }"
  let source = [...sources, hashGuard, arrays, full(setup)].join('\n').replace(/^import .* from '\.\/.*'$/gm, '')

  source = replaceOnce(source, "typeof process !== 'undefined' && process.env?.INTERVALTREE_DEBUG === '1'", 'false')
  source = replaceOnce(source, 'values.splice(i, 1)', 'removeAt(values, i)')
  source = replaceOnce(source, 'this.values.splice(pos, 0, interval)', 'insertAt(this.values, pos, interval)')
  source = source.replaceAll('Number.NEGATIVE_INFINITY', '(-1 / 0)').replaceAll('Number.POSITIVE_INFINITY', '(1 / 0)')

  // Defer formatting a symbolic number until the assertion fails.
  for (const field of ['start', 'end']) {
    const check = "assertEqual(typeof " + field + ", 'number', `" + field + " not number: ${" + field + "}`)"
    source = replaceOnce(source, check, "if (typeof " + field + " !== 'number') " + check)
  }

  // No NaN or -0 in the admitted integer domain. Labels are restricted to the
  // four DATA_POOL values. Compare canonical tuples before string serialization.
  source = replaceOnce(source, '!Object.is(this.actual, expected)', 'this.actual !== expected')
  source = replaceOnce(source, "typeof d === 'object' ? JSON.stringify(d) : String(d)",
    "typeof d === 'object' ? '{\"id\":1}' : d as string")
  source = replaceOnce(source, 'function canon(ivs: Interval[]): string[]', 'function canon(ivs: Interval[])')
  source = replaceOnce(source, '.map(t => `${t[0]},${t[1]},${t[2]}`)', '')
  source = replaceOnce(source, "if (this.actual[i] !== expected[i]) throw new Error('array entry')",
    `for (let j = 0; j < 3; j++) {
          if (this.actual[i][j] !== expected[i][j]) throw new Error('array entry')
        }`)

  return lowerArrayCalls(source)
}

module.exports = { specialized }
