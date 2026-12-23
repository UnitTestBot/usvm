'use strict'

const title = 'Availability after two interruptions'
const law = 'Subtracting two interruptions from the union of two shifts agrees with both orders of individual cuts and an independent endpoint partition. Repeating the subtraction changes nothing.'
const limit = 1000000
const parameters = [
  ['firstShiftStart', -limit, limit],
  ['secondShiftStart', -limit, limit],
  ['shiftLength', 1, limit],
  ['firstBreakStart', -limit, limit],
  ['secondBreakStart', -limit, limit],
  ['breakLength', 1, limit],
]

const signature = 'q0: number, q1: number, q2: number, q3: number, q4: number, q5: number'

const full = `import { IntervalTree } from './upstream/src/IntervalTree'

type Range = [number, number]

function tree(ranges: Range[]): IntervalTree {
  const result = new IntervalTree()
  for (const [start, end] of ranges) result.addInterval(start, end)
  return result
}

function covered(ranges: Range[], point: number): boolean {
  return ranges.some(([start, end]) => start <= point && point < end)
}

// Membership is constant between consecutive distinct endpoints, including
// the left endpoint. Coalescing adjacent accepted cells gives the exact union.
function matches(actual: IntervalTree, shifts: Range[], breaks: Range[]): boolean {
  const endpoints = [...new Set([...shifts, ...breaks].flat())].sort((a, b) => a - b)
  const expected: Range[] = []
  for (let i = 0; i < endpoints.length; i++) {
    const x = endpoints[i]
    const available = covered(shifts, x) && !covered(breaks, x)
    if (actual.contains(x) !== available) return false
    if (!available) continue

    const previous = expected[expected.length - 1]
    if (previous && previous[1] === x) previous[1] = endpoints[i + 1]
    else expected.push([x, endpoints[i + 1]])
  }

  const ranges = actual.toArray()
  if (actual.size !== expected.length || ranges.length !== expected.length) return false
  return expected.every(([a, b], i) => ranges[i].start === a && ranges[i].end === b)
}

export function property(${signature}): boolean {
  const shifts: Range[] = [[q0, q0 + q2], [q1, q1 + q2]]
  const breaks: Range[] = [[q3, q3 + q5], [q4, q4 + q5]]
  const joined = tree([shifts[0]]).rangeUnion(tree([shifts[1]]))
  if (!matches(joined, shifts, [])) return false

  const mask = tree(breaks)
  const difference = joined.difference(mask)
  if (!matches(difference, shifts, breaks)) return false
  if (!matches(joined, shifts, [])) return false

  const forward = joined.clone()
  forward.chopAll(breaks)
  if (!matches(forward, shifts, breaks)) return false

  const reverse = joined.clone()
  reverse.chop(q4, q4 + q5)
  reverse.chop(q3, q3 + q5)
  if (!matches(reverse, shifts, breaks)) return false

  const repeated = difference.difference(mask)
  if (!matches(repeated, shifts, breaks)) return false
  return matches(joined, shifts, []) && mask.equals(tree(breaks))
}
`

// Prefer an exact handover between adjacent shifts and adjacent interruptions.
// On other schedules also seek adjacent interruptions or aligned ends.
const short = `export function property(${signature}): boolean {
  if (q0 + q2 === q1) {
    if (q3 + q5 === q1) {
      if (q4 === q1) return false
    }
    return true
  }

  if (q3 + q5 === q4) return false
  if (q0 + q2 === q4 + q5) return false
  if (q1 + q2 === q3) return false
  return true
}
`

function aware(query, index) {
  const [a, b, width, c, d, duration] = query
  const pivot = Math.max(b, -limit + Math.max(width, duration))
  const offset = [0, -1, 1][Math.floor(index / 6) % 3]
  const bounded = start => Math.max(-limit, Math.min(limit, start))

  switch (index % 6) {
    case 0: return [pivot - width, pivot, width, pivot - duration, bounded(pivot + offset), duration]
    case 1: return [a, b, width, bounded(a + offset), d, duration]
    case 2: return [a, b, width, c, bounded(b + width - duration + offset), duration]
    case 3: return [a, bounded(a + width + offset), width, c, d, duration]
    case 4: return [a, b, width, c, bounded(c + duration + offset), duration]
    default: return [a, a, width, c, bounded(c + offset), duration]
  }
}

const edits = [
  {
    id: 'separate-touching-shifts',
    file: 'upstream/src/IntervalTree.ts',
    before: 'if (current.start <= last.end)',
    after: 'if (current.start < last.end)',
  },
  {
    id: 'skip-one-unit-left-fragment',
    file: 'upstream/src/rangeSubtraction.ts',
    before: 'if (ivStart < cStart)',
    after: 'if (ivStart + 1 < cStart)',
  },
  {
    id: 'skip-one-unit-right-fragment',
    file: 'upstream/src/IntervalTree.ts',
    before: 'if (iv.end > end)',
    after: 'if (iv.end > end + 1)',
  },
]

module.exports = { title, law, parameters, full, short, aware, edits }
