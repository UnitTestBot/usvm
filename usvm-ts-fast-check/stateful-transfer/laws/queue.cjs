'use strict'

const title = 'Dispatch followed by two reminders'
const law = 'After dispatching the earliest job, add reminders one and two periods later. ' +
  'Reversing insertion order and translating the clock must preserve the whole dispatch sequence, including ties.'
const limit = 1000000
const parameters = [
  ['releaseA', 0, limit], ['delayA', 0, limit],
  ['releaseB', 0, limit], ['delayB', 0, limit],
  ['deadlineC', 0, 2 * limit], ['period', 1, limit / 4],
]
const signature = 'q0: number, q1: number, q2: number, q3: number, q4: number, q5: number'

const full = `import PriorityQueue from "./upstream/src/index";

function low(a: number, b: number): number { return a < b ? a : b; }
function high(a: number, b: number): number { return a < b ? b : a; }

function take(queue: PriorityQueue<number>, expected: number, remaining: number): boolean {
  if (queue.peek() !== expected) return false;
  if (queue.poll() !== expected) return false;
  return queue.size() === remaining;
}

function exhausted(queue: PriorityQueue<number>): boolean {
  return queue.empty() && queue.peek() === null && queue.poll() === null && queue.size() === 0;
}

export function property(${signature}): boolean {
  const a = q0 + q1;
  const b = q2 + q3;
  const c = q4;
  const shift = q0 + 1;
  const original = new PriorityQueue<number>(4, (x: number, y: number) => x - y);
  const translated = new PriorityQueue<number>(4, (x: number, y: number) => x - y);
  original.add(a);
  original.add(b);
  original.add(c);
  translated.add(c + shift);
  translated.add(b + shift);
  translated.add(a + shift);

  // Sort the three deadlines independently with a fixed comparison network.
  const left = low(a, b);
  const right = high(a, b);
  const first = low(left, c);
  const second = low(right, high(left, c));
  const third = high(right, c);
  if (!take(original, first, 2)) return false;
  if (!take(translated, first + shift, 2)) return false;

  const reminder = first + q5;
  const followUp = reminder + q5;
  original.add(reminder);
  original.add(followUp);
  translated.add(followUp + shift);
  translated.add(reminder + shift);

  // Merge two sorted pairs, retaining both occurrences of each tied deadline.
  const middleA = high(second, reminder);
  const middleB = low(third, followUp);
  const expected = [low(second, reminder), low(middleA, middleB), high(middleA, middleB), high(third, followUp)];
  for (let i = 0; i < 4; i++) {
    if (!take(original, expected[i], 3 - i)) return false;
    if (!take(translated, expected[i] + shift, 3 - i)) return false;
  }
  return exhausted(original) && exhausted(translated);
}
`

// In the A, B, C order, can both reminders coincide with pending deadlines?
const short = `export function property(${signature}): boolean {
  const a = q0 + q1;
  const b = q2 + q3;
  if (a + q5 !== b) return true;
  if (b + q5 !== q4) return true;
  return false;
}
`

function decompose(deadline, sample) {
  const min = Math.max(0, deadline - limit)
  const max = Math.min(deadline, limit)
  const release = min + sample % (max - min + 1)
  return [release, deadline - release]
}

function aware(query, index) {
  const [releaseA, delayA, releaseB, delayB, c, period] = query
  const start = (releaseA + delayA + c) % (2 * limit - 2 * period)
  const offset = [0, -1, 1]
  const middle = start + period + offset[index % 3]
  const end = start + 2 * period + offset[Math.floor(index / 3) % 3]
  const deadlines = [start, middle, end]
  const rotation = Math.floor(index / 9) % 3
  const a = deadlines[rotation]
  const b = deadlines[(rotation + 1) % 3]
  const last = deadlines[(rotation + 2) % 3]
  return [...decompose(a, releaseA + delayA), ...decompose(b, releaseB + delayB), last, period]
}

const file = 'upstream/src/index.ts'
const edits = [
  { id: 'sift-tolerance', file, before: 'this._comparator!(item, e) >= 0', after: 'this._comparator!(item, e) >= -1' },
  { id: 'opposite-child', file, before: 'this._comparator!(object, this._queue[right]) > 0',
    after: 'this._comparator!(object, this._queue[right]) < 0' },
  { id: 'sink-tolerance', file, before: 'this._comparator!(item, object) <= 0',
    after: 'this._comparator!(item, object) <= 1' },
]

module.exports = { title, law, parameters, full, short, aware, edits }
