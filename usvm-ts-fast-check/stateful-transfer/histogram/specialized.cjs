'use strict'

const { specializationState } = require('./subject.cjs')

// Partial evaluation for the separate fixed-setup control. Keep the two scans
// independent: the implementation skips a gap and stops at the maximum, whereas
// the reference visits every index. A zero count cannot be the first rank crossing.
function scan(histogram, bounded) {
  const first = bounded ? histogram.lowestNonZeroCountsIndex() : 1
  const last = bounded ? histogram.highestNonZeroCountsIndex() : histogram.countsArrayLength - 1
  const rows = []
  let cumulative = 0
  for (let i = 0; i <= last; i = i === 0 ? first : i + 1) {
    const count = histogram.getCountAtIndex(i)
    if (count === 0) continue

    cumulative += count
    const value = histogram.valueFromIndex(i)
    const low = histogram.lowestEquivalentValue(value)
    const high = histogram.highestEquivalentValue(value)
    rows.push({ cumulative, low, high })
  }
  return rows
}

function spacing(value) {
  return 2 ** (Math.floor(Math.log2(value)) - 52)
}

// With at most 40 records, rounding both divisions and the multiplication,
// adding one ULP to the percentile and subtracting one ULP from the rank
// change the exact rank by less than 1e-12. Non-ties are >= 1/10000 apart.
// Thus only an integer grid point exactly on a boundary needs binary64 math.
function crossing(total, cumulative, bounded) {
  const boundary = cumulative * 10000
  const index = boundary / total
  if (boundary % total !== 0) return `q < ${Math.ceil(index)}`

  // At equality q = boundary / total. Keep both roundings in the original
  // order. Endpoints do not get the extra step above a hundredth of a percent.
  const step = index === 10000 ? 0 : spacing(index / 100)
  const rank = `(((${index} / 100) + ${step}) / 100) * ${total}`
  // For k >= 1, max(ceil(rank), 1) <= k iff rank <= k. The implementation
  // subtracts one ULP before ceil, so the next double above k also qualifies.
  const limit = bounded ? cumulative + spacing(cumulative) : cumulative
  // The query is integral. Including the boundary raises the strict bound by one.
  return `q < ${index} + (${rank} <= ${limit} ? 1 : 0)`
}

function scanSource(name, histogram, bounded) {
  const rows = scan(histogram, bounded)
  const checks = rows.map(({ cumulative, high }) => {
    const reached = crossing(histogram.totalCount, cumulative, bounded)
    return `  if (${reached}) return ${high};`
  })

  return `function ${name}(q: number): number {
  if (q === 0) return ${rows[0]?.low ?? 0};
${checks.join('\n')}
  return 0;
}`
}

function specialized(setup) {
  const { histogram, iteratorMatches } = specializationState(setup)
  return `// Specialized histogram control. Only the query runs symbolically.
${scanSource('boundedScan', histogram, true)}
${scanSource('referenceScan', histogram, false)}
export function property(q0: number): boolean {
  return boundedScan(q0) === referenceScan(q0) && ${iteratorMatches};
}
`
}

module.exports = { specialized }
