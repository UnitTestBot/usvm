// Appended to the frozen guarded.cjs prelude by fast.py. Its instantiate()
// compiles the original property against the instrumented designated module.
// Node performance.now() includes startup, parsing and TypeScript transpilation.
const fc = require('node:module').createRequire(path.join(process.argv[4], 'package.json'))('fast-check');
const {performance: timer} = require('node:perf_hooks');
assert.equal(fc.__version, '4.9.0');
assert.equal(ts.version, '5.9.2');
assert.equal(process.version, 'v22.23.1');
assert.equal(spec.budget, 18000);
const evaluate = instantiate(marked);
const arbitrary = fc.tuple(...spec.domains.map(({min, max}) => fc.integer({min, max})));
const seen = new Set();
const discoveries = [];
const prefix = [];
let runs = 0;
let targetAt = null;
let lastAt = null;
let expired = 0;
const property = fc.property(arbitrary, xs => {
  const result = evaluate(xs);
  const at = timer.now();
  if (at > spec.budget) {
    ++expired;
    return true;
  }
  if (result.outcome !== 'HOLDS') throw Error('Unexpected verdict ' + result.outcome);
  ++runs;
  lastAt = at;
  if (runs <= 160) prefix.push(xs);
  const count = seen.size;
  for (const branch of result.branches) seen.add(branch);
  const firstHit = result.hit && targetAt === null;
  if (firstHit) targetAt = at;
  if (firstHit || count !== seen.size) {
    discoveries.push({index: runs, at, xs, hit: result.hit, branches: result.branches});
  }
  return true;
});

const ready = timer.now();
assert.ok(ready < spec.budget);
const parameters = {
  seed: spec.seed,
  numRuns: 1_000_000_000,
  interruptAfterTimeLimit: Math.ceil(spec.budget - ready),
  endOnFailure: true,
};
const details = fc.check(property, parameters);
const finish = timer.now();
if (details.failed) throw Error('Unexpected property failure: ' + JSON.stringify(details.counterexample));
assert.equal(details.interrupted, true);
assert.equal(details.numRuns, runs + expired);
assert.equal(prefix.length, 160);

const bytes = Buffer.alloc(8 * prefix.length * spec.domains.length);
let offset = 0;
for (const xs of prefix) {
  for (const x of xs) offset = bytes.writeDoubleBE(x, offset);
}
const digest = crypto.createHash('sha256').update(bytes).digest('hex');
console.log(JSON.stringify({
  seed: spec.seed, node: process.version, fastCheck: fc.__version, typescript: ts.version,
  budget: spec.budget, ready, finish, lastAt, runs, expired, targetAt, conditions,
  prefix, digest, discoveries, branches: [...seen].sort(),
}));
