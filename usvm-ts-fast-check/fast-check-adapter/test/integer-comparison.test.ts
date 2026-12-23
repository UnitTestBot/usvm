import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test, { type TestContext } from 'node:test';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import fc from 'fast-check';
import { prepareIntegerComparison } from '../offline/integer-comparison.js';
import type { PropertyManifestWire } from '../src/execute-property.js';
import { buildPropertyArbitrary } from '../src/property-arbitrary.js';

const manifest: PropertyManifestWire = {
  propertyId: 'compare',
  predicate: { module: 'property.ts', exportName: 'property', executionKind: 'sync' },
  inputs: [
    { name: 'x', domain: { kind: 'integer', min: -100, max: 100 } },
    { name: 'y', domain: { kind: 'integer', min: 0, max: 5000 } },
    { name: 'z', domain: { kind: 'integer', min: -8, max: 8 } },
  ],
};

async function fixture(t: TestContext): Promise<string> {
  const root = await mkdtemp(join(tmpdir(), 'integer-comparison-'));
  t.after(() => rm(root, { recursive: true, force: true }));

  await writeFile(join(root, 'property.ts'), `
    import { offset } from './offset.js';
    throw new Error('This module must never execute');
    export function property(x: number) { return x * 11 + offset === 37; }
  `);
  await writeFile(join(root, 'offset.ts'), 'export const offset = 9 + 27;');
  return root;
}

test('both streams have stable digests and the baseline matches the regular sampler', async t => {
  const root = await fixture(t);
  const compare = await prepareIntegerComparison(manifest, [root]);
  const options = { seed: -273, count: 128 };
  const arbitrary = buildPropertyArbitrary(manifest, 'source-neighbors', [11, 37, 9, 27]);

  const result = compare(options);
  const prefix = compare({ ...options, count: 64 });

  assert.deepEqual(result, compare(options));
  assert.deepEqual(result.sourceSampling.sources.map(s => s.module), ['property.ts', 'offset.ts']);
  assert.deepEqual(result.sourceNeighbors.inputs, fc.sample(arbitrary, { seed: options.seed, numRuns: options.count }));
  assert.equal(result.sourceNeighbors.sha256, '148ef4af3f0a5b60e890bd8ace1ae8b7d57202b5ef19659e14af9525ac5037c3');
  assert.equal(result.arithmetic.sha256, '91ae514acc8795da18ee5733789cb432aeb07934d9a1cba29f86f7cd7ebc15dc');
  assert.deepEqual(prefix.sourceNeighbors.inputs, result.sourceNeighbors.inputs.slice(0, 64));
  assert.deepEqual(prefix.arithmetic.inputs, result.arithmetic.inputs.slice(0, 64));
});

test('each proposal changes at most one coordinate and preserves all bounds', async t => {
  const root = await fixture(t);
  const compare = await prepareIntegerComparison(manifest, [root]);

  const { sourceNeighbors, arithmetic } = compare({ seed: 0x7fffffff, count: 1000 });

  let changed = 0;
  for (const [index, tuple] of arithmetic.inputs.entries()) {
    const original = sourceNeighbors.inputs[index]!;
    const differences = tuple.filter((value, i) => value !== original[i]).length;
    changed += differences;
    assert.ok(differences <= 1);
    assert.notEqual(tuple, original);
    assert.ok(tuple.every(n => Number.isSafeInteger(n) && !Object.is(n, -0)));
    assert.ok(tuple[0]! >= -100 && tuple[0]! <= 100);
    assert.ok(tuple[1]! >= 0 && tuple[1]! <= 5000);
    assert.ok(tuple[2]! >= -8 && tuple[2]! <= 8);
  }
  assert.ok(changed > 0 && changed < arithmetic.inputs.length);
});

test('unary arithmetic keeps the original value when the domain admits no change', async t => {
  const root = await fixture(t);
  const inputs = [{ name: 'x', domain: { kind: 'integer', min: -5, max: -5 } }];
  const compare = await prepareIntegerComparison({ ...manifest, inputs }, [root]);

  const { sourceNeighbors, arithmetic } = compare({ seed: -0x80000000, count: 128 });

  assert.deepEqual(arithmetic, sourceNeighbors);
  assert.ok(arithmetic.inputs.every(([x]) => x === -5));
});

test('rejects unsupported domains, dependent generators, missing sources and invalid parameters', async t => {
  const root = await fixture(t);
  const inputs = [{ name: 'flag', domain: { kind: 'boolean' } }];
  const generator = { id: 'index', kind: 'array-index', arrayInputIndex: 0, indexInputIndex: 1 } as const;
  const missing = { ...manifest.predicate, module: 'absent.ts' };
  const compare = await prepareIntegerComparison(manifest, [root]);

  await assert.rejects(prepareIntegerComparison({ ...manifest, inputs }, [root]), /integer/);
  await assert.rejects(prepareIntegerComparison({ ...manifest, generator }, [root]), /independent/);
  await assert.rejects(prepareIntegerComparison({ ...manifest, precondition: manifest.predicate }, [root]), /precondition/);
  await assert.rejects(prepareIntegerComparison({ ...manifest, predicate: missing }, [root]), /predicate source/);
  assert.throws(() => compare({ seed: 0x80000000, count: 1 }), /seed/);
  assert.throws(() => compare({ seed: 0, count: 0 }), /count/);
});

test('CLI resolves roots relative to the JSON file and refuses explicit examples', async t => {
  const root = await fixture(t);
  const file = join(root, 'request.json');
  const cli = fileURLToPath(new URL('../offline/compare-cli.js', import.meta.url));
  const run = () => promisify(execFile)(process.execPath, [cli, file, '-273', '128']);
  const property = { id: 'compare', predicate: manifest.predicate, inputs: manifest.inputs };
  await writeFile(file, JSON.stringify({ sourceRoot: '.', property }));

  const { stdout, stderr } = await run();
  const compare = await prepareIntegerComparison(manifest, [root]);

  assert.equal(stderr, '');
  assert.deepEqual(JSON.parse(stdout), compare({ seed: -273, count: 128 }));

  await writeFile(file, JSON.stringify(manifest));
  assert.equal((await run()).stdout, stdout);

  await writeFile(file, JSON.stringify({ manifest, sourceRoots: ['.'], examples: [] }));
  assert.equal((await run()).stdout, stdout);

  await writeFile(file, JSON.stringify({ manifest, sourceRoots: ['.'], examples: [[1, 2, 3]] }));
  await assert.rejects(run(), /Examples/);
});
