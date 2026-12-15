// Time offsets and durations of three consecutive entries in a work log (ms).
export function property(a: number, lengthA: number, b: number, lengthB: number, c: number): boolean {
  const aEnd = a + lengthA
  const bStart = b
  const bEnd = b + lengthB
  const cStart = c

  // One simultaneous pass cannot use a combined pair again.
  let parallel = 3
  if (aEnd === bStart) parallel = parallel - 1
  else if (bEnd === cStart) parallel = parallel - 1

  // A sequential pass also checks the right endpoint of a merged run.
  let sequential = 3
  if (aEnd === bStart) sequential = sequential - 1
  if (bEnd === cStart) sequential = sequential - 1
  return parallel === sequential
}
