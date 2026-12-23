// Fixed-count Node control. Retain input tuples for a bit-exact comparison after fc.check.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const local = require('node:module').createRequire(path.join(process.argv[2], 'package.json'));
const fc = local('fast-check');
local('tsx/cjs/api').register();

const request = JSON.parse(fs.readFileSync(0, 'utf8'));
const { inputs, predicate } = request.manifest;
const fn = require(path.join(request.sourceRoots[0], predicate.module))[predicate.exportName];
const arbitrary = fc.tuple(...inputs.map(({ domain }) => fc.integer({ min: domain.min, max: domain.max })));
const prefix = [];
const property = fc.property(arbitrary, xs => {
  prefix.push(xs);
  return fn(...xs);
});

const start = performance.now();
const run = fc.check(property, { seed: request.seed, numRuns: request.numRuns });
const checkMs = performance.now() - start;

assert.equal(run.failed, false);
assert.equal(run.numRuns, request.numRuns);
assert.equal(run.numSkips, 0);
assert.equal(run.numShrinks, 0);
assert.equal(prefix.length, request.numRuns);
assert.equal(fc.__version, '4.9.0');
console.log(JSON.stringify({ prefix, checkMs, seed: run.seed, node: process.version, fastCheck: fc.__version }));
