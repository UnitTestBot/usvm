// NTSC 30000/1001 fps, 48 kHz audio and milliseconds in 240000 ticks/s.
export function property(frame: number, sample: number, millis: number): boolean {
  const a = frame * 8008
  const b = sample * 5
  const c = millis * 240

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
