import assert from 'node:assert/strict';
import type { Profiler } from 'node:inspector';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { CoverageNovelty } from '../src/coverage-novelty.js';

const root = fileURLToPath(new URL('./', import.meta.url));

function sample(children: Profiler.CoverageRange[] = [], count = 1): Profiler.ScriptCoverage[] {
  return [{
    scriptId: '1',
    url: import.meta.url,
    functions: [{
      functionName: 'subject',
      isBlockCoverage: true,
      ranges: [{ startOffset: 0, endOffset: 100, count }, ...children],
    }],
  }];
}

const skippedLeft = { startOffset: 10, endOffset: 20, count: 0 };
const skippedRight = { startOffset: 40, endOffset: 60, count: 0 };

test('a previously skipped interval can first execute after 64 identical inputs', () => {
  const novelty = new CoverageNovelty([root]);
  const skipped = sample([skippedLeft]);
  const original = structuredClone(skipped);

  assert.equal(novelty.observe(skipped), 2);
  for (let i = 1; i < 64; i++) assert.equal(novelty.observe(skipped), 0);

  assert.equal(novelty.observe(sample()), 2);
  assert.equal(novelty.observe(sample()), 0);
  assert.deepEqual(skipped, original);
});

test('zero-count intervals matter while positive counter changes alone do not', () => {
  const novelty = new CoverageNovelty([root]);

  assert.equal(novelty.observe(sample()), 2);
  assert.equal(novelty.observe(sample([{ ...skippedLeft, count: 2 }], 3)), 0);
  assert.equal(novelty.observe(sample([skippedLeft])), 2);
  assert.equal(novelty.observe(sample([skippedLeft], 3)), 0);
});

test('a new combination of known outcomes has lower priority than a new outcome', () => {
  const novelty = new CoverageNovelty([root]);

  assert.equal(novelty.observe(sample([skippedLeft])), 2);
  assert.equal(novelty.observe(sample([skippedRight])), 2);
  assert.equal(novelty.observe(sample()), 1);
  assert.equal(novelty.observe(sample([skippedLeft, skippedRight])), 1);
  assert.equal(novelty.observe(sample()), 0);
});

test('nested intervals inherit their enclosing outcome and keep a separate function identity', () => {
  const novelty = new CoverageNovelty([root]);
  const outer = { startOffset: 5, endOffset: 30, count: 2 };
  const nested = sample([outer, skippedLeft]);
  const inner = sample([skippedLeft]);
  inner[0]!.functions[0]!.ranges[0] = outer;

  assert.equal(novelty.observe(nested), 2);
  assert.equal(novelty.observe(sample([skippedLeft])), 0);
  assert.equal(novelty.observe(inner), 2);
});

test('only active project blocks can influence selection', () => {
  const adapter = new URL('../src/execution-coverage-worker.js', import.meta.url).href;
  const novelty = new CoverageNovelty([fileURLToPath(new URL('../../', import.meta.url))]);
  const outside = new CoverageNovelty([fileURLToPath(new URL('../src/', import.meta.url))]);
  const inactive = sample();
  inactive[0]!.functions[0]!.isBlockCoverage = false;

  assert.equal(novelty.observe([]), 0);
  assert.equal(novelty.observe(inactive), 0);
  assert.equal(novelty.observe(sample([], 0)), 0);
  assert.equal(outside.observe(sample()), 0);
  const dependency = new URL('../../node_modules/typescript/lib/typescript.js', import.meta.url).href;
  for (const url of [adapter, 'node:fs', 'file:///%00', dependency]) {
    assert.equal(novelty.observe([{ ...sample()[0]!, url }]), 0);
  }
  assert.equal(novelty.observe(sample()), 2);
});

test('a full combination cache still admits a new block outcome', () => {
  const novelty = new CoverageNovelty([root]);
  const holes = Array.from({ length: 10 }, (_, i) => ({ startOffset: i * 2 + 1, endOffset: i * 2 + 2, count: 0 }));
  for (let mask = 0; mask < 1024; mask++) {
    novelty.observe(sample(holes.filter((_, i) => (mask & (1 << i)) !== 0)));
  }

  assert.equal(novelty.observe(sample([skippedRight])), 2);
  assert.equal(novelty.observe(sample([skippedRight])), 0);
});
