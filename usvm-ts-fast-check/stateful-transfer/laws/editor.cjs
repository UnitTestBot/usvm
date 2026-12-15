'use strict'

const title = 'Moving a cursor across two disjoint replacements'
const law = 'A simultaneous edit and two sequential edits agree on both affinities. Inverting the edit with its recovery offset restores the original cursor, including deleted positions.'
const parameters = [
  ['row', 0, 100000], ['column', 0, 79], ['removed', 1, 4096],
  ['inserted', 1, 4096], ['gap', 1, 4096], ['cursor', 0, 8020000],
]

const signature = 'q0: number, q1: number, q2: number, q3: number, q4: number, q5: number'

const full = `import { StepMap } from "./upstream/subject"

function check(edit: StepMap, first: StepMap, second: StepMap, cursor: number, side: number): boolean {
  const mapped = edit.mapResult(cursor, side)
  const sequential = second.map(first.map(cursor, side), side)
  if (mapped.pos !== sequential || edit.map(cursor, side) !== sequential) return false

  const inverse = edit.invert()
  const token = mapped.recover
  if (token === null) return !mapped.deleted && inverse.map(mapped.pos, side) === cursor

  return mapped.deleted && inverse.touches(mapped.pos, token) && inverse.recover(token) === cursor
}

export function property(${signature}): boolean {
  const start = q0 * 80 + q1
  const secondStart = start + q2 + q4
  const first = new StepMap([start, q2, q3])
  const second = new StepMap([start + q3 + q4, q3, q2])
  const edit = new StepMap([start, q2, q3, secondStart, q3, q2])
  return check(edit, first, second, q5, -1) && check(edit, first, second, q5, 1)
}`

// Target the seams and interiors of both replacements, independently of their implementation.
const short = `export function property(${signature}): boolean {
  const a = q0 * 80 + q1
  const b = a + q2
  const c = b + q4
  if (q5 < a) return true
  if (q5 === a) return false
  if (q5 < b) return false
  if (q5 === b) return false
  if (q5 < c) return true
  if (q5 === c) return false
  if (q5 < c + q3) return false
  if (q5 === c + q3) return false
  return true
}`

function aware(query, index) {
  const [row, column, removed, inserted, gap] = query
  const a = row * 80 + column
  const b = a + removed
  const c = b + gap
  const d = c + inserted
  const seams = [a, b, c, d, a + Math.floor(removed / 2), c + Math.floor(inserted / 2)]
  const offset = [0, 1, -1][Math.floor(index / seams.length) % 3]
  const position = Math.max(0, seams[index % seams.length] + offset)
  return [...query.slice(0, -1), position]
}

const edits = [
  { id: 'reuse-first-index', before: 'makeRecover(i / 3, pos - start)', after: 'makeRecover(0, pos - start)' },
  { id: 'forget-prior-delta', before: 'let start = this.ranges[i] - (this.inverted ? diff : 0)\n      if (start > pos) break\n      let oldSize = this.ranges[i + oldIndex], end', after: 'let start = this.ranges[i]\n      if (start > pos) break\n      let oldSize = this.ranges[i + oldIndex], end' },
  { id: 'lose-left-affinity', before: 'if (assoc < 0 ? pos != start : pos != end)', after: 'if (pos != end)' },
].map(edit => ({ file: 'upstream/subject.ts', ...edit }))

module.exports = { title, law, parameters, full, short, aware, edits }
