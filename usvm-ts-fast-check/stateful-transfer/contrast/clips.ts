// Clip boundaries in 24, 25 and 30 fps time codes, converted to 600 ticks/s.
export function property(a: number, lengthA: number, b: number, lengthB: number, c: number): boolean {
  const aEnd = (a + lengthA) * 25
  const bStart = b * 24
  const bEnd = (b + lengthB) * 24
  const cStart = c * 20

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
