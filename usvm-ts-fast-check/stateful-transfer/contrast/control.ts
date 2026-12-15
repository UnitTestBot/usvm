// Three timestamps already expressed in milliseconds.
export function property(a: number, b: number, c: number): boolean {
  // Estimate the number of distinct events by subtracting matching pairs.
  let pairCount = 3
  if (a === b) pairCount = pairCount - 1
  if (b === c) pairCount = pairCount - 1
  if (a === c) pairCount = pairCount - 1

  // Count each new event only once.
  let distinct = 1
  if (b !== a) distinct = distinct + 1
  if (c !== a && c !== b) distinct = distinct + 1
  return pairCount === distinct
}
