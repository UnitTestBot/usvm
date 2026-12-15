'use strict'

// Enumerate both sides independently. Selection compares concrete covered sets.
// Only after freezing the pairs do we interpret the expressions as Boolean functions.
const assert = require('node:assert/strict')
const { load, compile } = require('./kit.cjs')

const operations = { '∪': 'rangeUnion', '∩': 'intersection', '∖': 'difference' }
const variables = ['A', 'B', 'C']
const selection = [[[0, 2]], [[1, 4]], [[3, 5]]]
const validation = [
  [], [[-8, -3], [2, 6]], [[-5, 0], [0, 5]], [[-2, 8], [1, 4]],
  [[-7, 2], [-1, 3]], [[-6, -4], [-2, 1], [4, 9]], [[-9, 7]], [[-3, -1], [1, 2], [3, 4]],
]

function* triples(fixtures) {
  for (const a of fixtures) {
    for (const b of fixtures) {
      for (const c of fixtures) yield [a, b, c]
    }
  }
}

function render(term, names = variables) {
  if (!term.op) return names[term.index]
  const args = [render(term.left, names), render(term.right, names)]
  if (term.op !== '∖') args.sort()
  return '(' + args.join(' ' + term.op + ' ') + ')'
}

function grammar() {
  const layers = [variables.map((name, index) => ({ name, index, used: 1 << index, ops: '' }))]
  for (let size = 1; size <= 3; size++) {
    const layer = []
    for (let i = 0; i < size; i++) {
      for (const left of layers[i]) {
        for (const right of layers[size - i - 1]) {
          if (left === right) continue
          const used = left.used | right.used
          if (size === 3 && used !== 7) continue
          for (const op of Object.keys(operations)) {
            if (op !== '∖' && left.name > right.name) continue
            const term = { op, left, right, used, ops: left.ops + right.ops + op }
            layer.push({ ...term, name: render(term) })
          }
        }
      }
    }
    layers.push(layer)
  }

  const pairs = []
  for (const left of layers[2]) {
    if (left.used !== 7) continue
    for (const right of layers[3]) {
      const kinds = new Set(left.ops + right.ops)
      if (left.op === right.op || kinds.size !== 3) continue
      pairs.push({ left, right })
    }
  }
  return { pairs }
}

function execute(term, input, subtraction = 'difference') {
  if (!term.op) return input[term.index]
  const left = execute(term.left, input, subtraction)
  const right = execute(term.right, input, subtraction)
  if (term.op === '∖' && subtraction === 'chop') {
    const copy = left.clone()
    for (const { start, end } of right.toArray()) copy.chop(start, end)
    return copy
  }
  return left[operations[term.op]](right)
}

// Canonicalize only the observation, never an intermediate operand.
function spans(tree) {
  const merged = []
  for (const { start, end } of tree.toArray()) {
    const previous = merged.at(-1)
    if (previous && previous[1] >= start) previous[1] = Math.max(previous[1], end)
    else merged.push([start, end])
  }
  return merged
}

function select(Tree) {
  const { pairs } = grammar()
  const terms = [...new Set(pairs.flatMap(p => [p.left, p.right]))]
  const solve = ranges => {
    const input = ranges.map(rs => Tree.fromTuples(rs))
    const observed = new Map(terms.map(t => [t, JSON.stringify(spans(execute(t, input)))]))
    return ({ left, right }) => observed.get(left) === observed.get(right)
  }

  const disjoint = [selection[0], selection[2], [[6, 8]]]
  let candidates = pairs.filter(solve(disjoint))
  const isolated = candidates.length
  for (const ranges of triples(selection)) candidates = candidates.filter(solve(ranges))

  const names = ['ABC', 'ACB', 'BAC', 'BCA', 'CAB', 'CBA']
  const representatives = new Map()
  for (const { left, right } of candidates) {
    const notation = names.map(n => render(left, n) + ' = ' + render(right, n))
    const key = notation.sort()[0]
    if (!representatives.has(key)) representatives.set(key, { left, right })
  }
  return {
    stats: { terms: terms.length, pairs: pairs.length, isolated, matched: candidates.length,
      distinctUpToRenaming: representatives.size },
    representatives,
  }
}

function membership(term, flags) {
  if (!term.op) return flags[term.index]
  const a = membership(term.left, flags)
  const b = membership(term.right, flags)
  if (term.op === '∪') return a || b
  if (term.op === '∩') return a && b
  assert.equal(term.op, '∖')
  return a && !b
}

function truth(term) {
  return Array.from({ length: 8 }, (_, mask) => {
    const flags = variables.map((_, i) => (mask & (1 << i)) !== 0)
    return membership(term, flags)
  })
}

function verify(Tree, { left, right }, fixtures = validation) {
  const values = truth(left)
  assert.deepEqual(truth(right), values)
  for (let i = 0; i < 3; i++) {
    const depends = values.some((v, mask) => v !== values[mask ^ (1 << i)])
    assert.ok(depends)
  }

  let tested = 0
  let empty = 0
  let fragmented = 0
  for (const ranges of triples(fixtures)) {
    const fresh = () => ranges.map(rs => Tree.fromTuples(rs))
    const lhs = spans(execute(left, fresh()))
    const rhs = spans(execute(right, fresh()))
    assert.deepEqual(lhs, rhs)

    // All endpoints are integers. Check every elementary cell in the finite hull.
    const expected = []
    const edges = ranges.flat(2)
    for (let x = Math.min(...edges); x < Math.max(...edges); x++) {
      const flags = ranges.map(rs => rs.some(([a, b]) => a <= x && x < b))
      if (!membership(left, flags)) continue
      const last = expected.at(-1)
      if (last && last[1] === x) last[1]++
      else expected.push([x, x + 1])
    }
    assert.deepEqual(lhs, expected)
    tested++
    if (lhs.length === 0) empty++
    if (lhs.length > 1) fragmented++
  }

  return { identity: left.name + ' = ' + right.name, table: values.map(Number).join(''), tested, empty, fragmented }
}

function canonicalRanges(tree) {
  const copy = tree.clone()
  copy.mergeOverlaps()
  return copy.toArray().map(r => [r.start, r.end])
}

function evaluatePair(Tree, pair, { observation, subtraction }, fixtures) {
  const observe = observation === 'spans' ? spans : canonicalRanges
  let differences = 0
  let sample = null
  for (const ranges of triples(fixtures)) {
    const compare = () => {
      const fresh = () => ranges.map(rs => Tree.fromTuples(rs))
      const lhs = observe(execute(pair.left, fresh()))
      const rhs = observe(execute(pair.right, fresh(), subtraction))
      return { lhs, rhs }
    }
    const first = compare()
    const equal = JSON.stringify(first.lhs) === JSON.stringify(first.rhs)
    if (equal) continue
    assert.deepEqual(compare(), first)
    differences++
    if (sample === null) sample = { ranges, ...first }
  }
  return { differences, sample }
}

function withTree(spec, test, edit = null) {
  // Use the same module loader as the study. The callback receives the pinned class.
  const driver = compile({ ...spec, full: `import { IntervalTree } from './upstream/src/IntervalTree'
export function property(run: (tree: typeof IntervalTree) => boolean): boolean {
  return run(IntervalTree)
}` }, { edit })
  let result
  driver([Tree => {
    result = test(Tree)
    return true
  }])
  return result
}

function discoverIdentities() {
  const spec = load('interval')
  const { stats, representatives } = withTree(spec, select)
  const pairs = [...representatives.values()]
  const laws = withTree(spec, Tree => pairs.map(pair => verify(Tree, pair)))

  // No edited program participates in enumeration or in selection. Only compare
  // the two generated expressions here, without the independent membership oracle.
  function assess(mode, selected = pairs, fixtures = validation) {
    const check = Tree => selected.map(pair => evaluatePair(Tree, pair, mode, fixtures))
    const original = withTree(spec, check)
    assert.ok(original.every(r => r.differences === 0))
    const edits = spec.edits.map(edit => {
      const results = withTree(spec, check, edit)
      const detected = results.flatMap(({ differences, sample }, i) => {
        if (!differences) return []
        const { left, right } = selected[i]
        return [{ identity: left.name + ' = ' + right.name, differences, sample }]
      })
      return { id: edit.id, detected }
    })
    return { ...mode, originalDifferences: 0, edits }
  }

  const modes = [
    { observation: 'spans', subtraction: 'difference' },
    { observation: 'canonicalRanges', subtraction: 'difference' },
    { observation: 'spans', subtraction: 'chop' },
    { observation: 'canonicalRanges', subtraction: 'chop' },
  ]
  // Modes 2–4 were added after seeing the baseline. Same identities, inputs and edits.
  const [baseline, ...followUp] = modes.map(mode => assess(mode))

  // The identity was selected after inspecting followUp. Use every triple
  // of empty or single intervals on five previously unused endpoints.
  const chosen = '(A ∖ (B ∖ C)) = ((A ∖ B) ∪ (A ∩ C))'
  const selected = pairs[laws.findIndex(law => law.identity === chosen)]
  assert.ok(selected)
  const fixtures = [[]]
  for (let a = 10; a < 14; a++) {
    for (let b = a + 1; b <= 14; b++) fixtures.push([[a, b]])
  }
  const check = withTree(spec, Tree => verify(Tree, selected, fixtures))
  const results = modes.map(mode => assess(mode, [selected], fixtures))
  const replication = { fixtures, check, results }
  return { revision: spec.revision, operations, selection, validation, stats, laws, baseline, followUp, replication }
}

if (require.main === module) console.log(JSON.stringify(discoverIdentities(), null, 2))

module.exports = { discoverIdentities }
