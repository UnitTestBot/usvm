'use strict'

const title = 'Cancellation of one measurement stream after regrouping'
const law = 'Both (A + B) + C and C + (B + A) have the exact multiset of all samples. ' +
  'After subtracting B, both retain A and C with their multiplicities and nearest ranks, even at ties.'

const parameters = [
  ['leftFirst', 1, 1023], ['leftSecond', 1, 1024],
  ['middleFirst', 1, 1023], ['middleSecond', 1, 1024],
  ['rightFirst', 1, 1023], ['rightSecond', 1, 1024],
  ['percentileHundredths', 0, 10000],
]
const signature = parameters.map((_, i) => 'q' + i + ': number').join(', ')

// With unit resolution and three significant digits, bucket zero stores
// each integer through 2047 separately. Counts here never exceed eleven.
const full = `import Int32Histogram from './upstream/src/Int32Histogram'

function stream(first: number, second: number, copies: number, reverse: boolean): Int32Histogram {
  const histogram = new Int32Histogram(1, 2047, 3)
  const sum = first + second
  if (reverse) {
    for (let i = 0; i < copies; i++) histogram.recordValue(sum)
    histogram.recordValue(second)
    histogram.recordValue(first)
  } else {
    histogram.recordValue(first)
    histogram.recordValue(second)
    histogram.recordValueWithCount(sum, copies)
  }
  return histogram
}

function matches(h: Int32Histogram, sorted: number[], q: number): boolean {
  if (h.totalCount !== sorted.length) return false
  let i = 0
  while (i < sorted.length) {
    const value = sorted[i]
    let j = i + 1
    while (j < sorted.length && sorted[j] === value) j++
    if (h.getCountAtIndex(value) !== j - i) return false
    i = j
  }

  const levels = [q, 10000, 2500, 0, 7500, q, 5000]
  const batch = h.getValuesAtPercentiles(...levels.map(level => level / 100))
  if (batch.length !== levels.length) return false
  for (let k = 0; k < levels.length; k++) {
    const rank = Math.max(1, Math.ceil(levels[k] * sorted.length / 10000))
    if (batch[k] !== sorted[rank - 1]) return false
  }
  return h.getValueAtPercentile(q / 100) === batch[0]
}

export function property(${signature}): boolean {
  const left = stream(q0, q1, 2, false)
  const middle = stream(q2, q3, 1, false)
  const right = stream(q4, q5, 2, false)
  left.add(middle)
  left.add(right)

  const regrouped = stream(q4, q5, 2, true)
  const inner = stream(q2, q3, 1, true)
  inner.add(stream(q0, q1, 2, true))
  regrouped.add(inner)

  const retained = [q0, q1, q0 + q1, q0 + q1, q4, q5, q4 + q5, q4 + q5]
  const all = retained.concat([q2, q3, q2 + q3]).sort((a, b) => a - b)
  if (!matches(left, all, q6) || !matches(regrouped, all, q6)) return false

  left.subtract(middle)
  regrouped.subtract(middle)
  retained.sort((a, b) => a - b)
  return matches(left, retained, q6) && matches(regrouped, retained, q6)
}
`

// A tie or an exact rank boundary is an intermediate observation only.
const short = `export function property(${signature}): boolean {
  const a = q0 + q1
  const b = q2 + q3
  const c = q4 + q5
  if (a === b && b === c) return false
  if (q2 === q3) return false
  if (q6 * 8 === 30000) return false
  return true
}
`

function aware(query, index) {
  const [a, b, c, d, e, f, p] = query
  const step = Math.floor(index / 6)
  const boundary = 1250 * (1 + step % 7)
  const delta = [0, -1, 1][Math.floor(step / 7) % 3]
  const level = boundary + delta

  switch (index % 6) {
    case 0: return [a, b, a, b, a, b, level]
    case 1: return [a, b, c, c, e, f, p]
    case 2: return [a, b, e, f, e, f, level]
    case 3: return [a, b, c, d, e, f, level]
    case 4: return [a, b, a, b, e, f, p]
    default: return [a, b, c, d, a, b, level]
  }
}

const file = 'upstream/src/JsHistogram.ts'
const edits = [
  { id: 'replace-on-merge', file,
    before: 'this.addToCountAtIndex(i, otherCount);', after: 'this.setCountAtIndex(i, otherCount);' },
  { id: 'subtract-one-per-value', file,
    before: 'this.addToCountAtIndex(i, -otherCount);', after: 'this.addToCountAtIndex(i, -1);' },
  { id: 'strict-scalar-rank', file,
    before: 'totalToCurrentIndex >= countAtPercentile', after: 'totalToCurrentIndex > countAtPercentile' },
]

module.exports = { title, law, parameters, full, short, aware, edits }
