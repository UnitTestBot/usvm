'use strict'

const ts = require('../../fast-check-adapter/node_modules/typescript')
const { hasFields, isDenseArray, inDomains } = require('../admission.cjs')
const { read } = require('./fetch.cjs')
const { files } = require('./sources.json')

const calendar = [[1970, 2037], [1, 12], [1, 28]]
const clock = [[0, 23], [0, 59], [0, 59]]
const domains = [[0, 24836], ...clock]

function sample(fc) {
  const tuple = bounds => fc.tuple(...bounds.map(([min, max]) => fc.integer({ min, max })))
  const times = Array.from({ length: 4 }, () => tuple(clock))

  return fc.record({
    setup: fc.record({
      date: tuple(calendar),
      times: fc.tuple(...times),
    }),
    query: tuple(domains),
  })
}

function validateSetup(setup) {
  const valid = hasFields(setup, ['date', 'times']) && inDomains(setup.date, calendar) &&
    isDenseArray(setup.times, 4) && setup.times.every(time => inDomains(time, clock))
  if (!valid) throw new RangeError('Invalid queue schedule')
}

function deadlines({ date: [year, month, day], times }) {
  return times.map(time => Date.UTC(year, month - 1, day, ...time) / 1000)
}

function aware(setup, query, index, observations) {
  const [key] = observations[index % observations.length]
  const day = Math.floor(key / 86400)
  const hour = Math.floor(key / 3600) % 24
  const minute = Math.floor(key / 60) % 60

  return [day, hour, minute, key % 60]
}

const parameters = 'q0: number, q1: number, q2: number, q3: number'
const lookup = '((q0 * 24 + q1) * 60 + q2) * 60 + q3'
const projection = `export function observe(${parameters}, a: number): number {
  return ${lookup} - a;
}`

// Use the same state transitions and array oracle for native checks and full USVM search.
const model = `
function evaluate(first: number, second: number, third: number, next: number, ${parameters}): boolean {
  const queue = new PriorityQueue<number>(3, (left: number, right: number) => left - right);
  const model: number[] = [];

  for (const job of [first, second, third]) {
    const added = queue.add(record(job));
    model.push(job);

    const headMatches = queue.peek() === Math.min(...model);
    const insertionMatches = added && queue.size() === model.length && headMatches;
    if (!insertionMatches) return false;
  }

  const earliest = Math.min(...model);
  model.splice(model.indexOf(earliest), 1);
  const polled = queue.poll();

  const headAfterPoll = queue.peek() === Math.min(...model);
  const pollMatches = polled === earliest && queue.size() === model.length && headAfterPoll;
  if (!pollMatches) return false;

  const added = queue.add(record(next));
  model.push(next);

  const headAfterAdd = queue.peek() === Math.min(...model);
  const insertionMatches = added && queue.size() === model.length && headAfterAdd;
  if (!insertionMatches) return false;

  queue.clear();
  model.length = 0;

  const query = ${lookup};
  const membershipMatches = queue.contains(query) === model.includes(query);
  return membershipMatches && queue.size() === model.length && queue.empty() && queue.peek() === null;
}
`

function full(setup) {
  // At each comparison the model contains one to three finite integer deadlines.
  // Use ordinary indexed reads here because the symbolic frontend lowers a spread
  // call to a method-value access. Native replay keeps the original Math.min.
  const client = model
    .replaceAll('Math.min(...model)', 'minimum(model)')
    .replace('model.splice(model.indexOf(earliest), 1)', 'removeEarliest(model, earliest)')
    .replace('model.includes(query)', '(model.length > 0 && model.includes(query))')
  return `import PriorityQueue from "./upstream/src/index";
function record(job: number): number { return job; }

function minimum(items: number[]): number {
  let result = items[0];
  for (let i = 1; i < items.length; i++) {
    if (items[i] < result) result = items[i];
  }
  return result;
}

// The minimum is present. Remove its first occurrence and preserve all ties.
function removeEarliest(items: number[], earliest: number): void {
  const index = items.indexOf(earliest);
  for (let i = index; i < items.length - 1; i++) {
    items[i] = items[i + 1];
  }
  items.length = items.length - 1;
}
${client}
export function property(${parameters}): boolean {
  return evaluate(${deadlines(setup).join(', ')}, q0, q1, q2, q3);
}
`
}

function instrument(source) {
  const file = ts.createSourceFile(files[0], source, ts.ScriptTarget.ES2022, true)
  const changes = []

  function visit(node) {
    if (ts.isIfStatement(node)) {
      const { line, character } = file.getLineAndCharacterOfPosition(node.getStart(file))
      const expression = node.expression
      const id = 'src/index.ts:' + (line + 1) + ':' + (character + 1)
      changes.push([expression.getStart(file), expression.end, `hit("${id}", (${expression.getText(file)}))`])
    }
    ts.forEachChild(node, visit)
  }

  visit(file)
  for (const [start, end, replacement] of changes.reverse()) {
    source = source.slice(0, start) + replacement + source.slice(end)
  }
  return source
}

function compile(source) {
  const { outputText } = ts.transpileModule(source + model, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  })

  // The compiled program is synchronous. A nested call gets its own observation buffer.
  let context
  const record = key => {
    context.observations.push([key])
    return key
  }
  const hit = (id, condition) => context.hit(id, condition)
  const evaluate = new Function('exports', 'hit', 'record', outputText + '\nreturn evaluate;')({}, hit, record)

  return (setup, query, callback) => {
    const saved = context
    const observations = []
    context = { hit: callback, observations }

    try {
      const ok = evaluate(...deadlines(setup), ...query)
      return { ok, observations }
    } finally {
      context = saved
    }
  }
}

const source = read(files[0])
const traced = compile(instrument(source))
const plain = compile(source)

function run(setup, query, variant, hit) {
  if (variant !== 'original') throw new Error('Unknown PriorityQueue variant ' + variant)
  const execute = hit ? traced : plain
  return execute(setup, query, hit)
}

module.exports = { domains, sample, validateSetup, run, edits: [], aware, projection, full, files }
