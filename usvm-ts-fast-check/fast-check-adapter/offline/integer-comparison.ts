import { createHash } from 'node:crypto';
import fc from 'fast-check';
import type { PropertyManifestWire } from '../src/execute-property.js';
import { buildPropertyArbitrary } from '../src/property-arbitrary.js';
import { sourceLiterals } from '../src/source-literals.js';

interface Bounds {
  min: number;
  max: number;
}

interface StreamOptions {
  seed: number;
  count: number;
}

/** Prepare once per property. Reading the literals never executes the TypeScript modules. */
export async function prepareIntegerComparison(manifest: PropertyManifestWire, sourceRoots: string[]) {
  if (manifest.generator || manifest.precondition || !manifest.inputs.length) {
    throw new Error('Expected independent integer inputs without a precondition');
  }

  const bounds = manifest.inputs.map(({ domain }) => {
    const integer = domain as Partial<Bounds> & { kind?: string };
    if (integer?.kind !== 'integer' || typeof integer.min !== 'number' || typeof integer.max !== 'number') {
      throw new Error('Expected bounded integer inputs');
    }

    return { min: integer.min, max: integer.max };
  });

  const { magnitudes, sampling } = await sourceLiterals(manifest, sourceRoots);
  if (!sampling.sources.length) throw new Error('Cannot read a TypeScript predicate source');

  // The normal adapter validates integer bounds and builds the unmodified baseline.
  const arbitrary = buildPropertyArbitrary(manifest, 'source-neighbors', magnitudes);
  const literals = [...new Set([0, 1, ...magnitudes.filter(Number.isSafeInteger)])].slice(0, 256);

  return ({ seed, count }: StreamOptions) => {
    if (!Number.isInteger(seed) || seed < -0x80000000 || seed > 0x7fffffff) {
      throw new Error('Expected a signed 32-bit seed');
    }
    if (!Number.isSafeInteger(count) || count < 1) throw new Error('Expected a positive sample count');

    const baseline = fc.sample(arbitrary, { seed, numRuns: count }) as number[][];
    const arithmeticSeed = createHash('sha256').update(`USVM-PBT-arithmetic-v1-${seed}`).digest().readInt32BE();
    const states = fc.sample(fc.integer({ min: 0, max: 0x7fffffff }), { seed: arithmeticSeed, numRuns: count });
    const arithmetic = baseline.map((tuple, index) => perturb(tuple, bounds, literals, states[index]!));

    return {
      seed,
      count,
      sourceSampling: sampling,
      sourceNeighbors: describe(baseline),
      arithmetic: describe(arithmetic),
    };
  };
}

function perturb(tuple: number[], bounds: Bounds[], literals: number[], state: number): number[] {
  // One local 32-bit LCG per tuple keeps the next tuple independent of rejected replacements.
  function draw(length: number): number {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
    return Math.floor((state / 0x100000000) * length);
  }

  const result = [...tuple];
  if (draw(2) === 0) return result;

  const index = draw(tuple.length);
  const other = tuple.filter((_, position) => position !== index);
  const x = other.length === 0 ? tuple[0]! : other[draw(other.length)]!;
  const y = other.length <= 1 ? literals[draw(literals.length)]! : other[draw(other.length)]!;
  const a = literals[draw(literals.length)]!;
  const b = literals[draw(literals.length)]!;
  const sign = draw(2) === 0 ? -1 : 1;

  const choices = [a + sign * b, a * b, a / b, x * a + sign * b, x + sign * y, x * y, x + sign * y + sign, x + sign * a];
  const value = choices[draw(choices.length)]!;
  const { min, max } = bounds[index]!;
  const valid = Number.isSafeInteger(value) && !Object.is(value, -0) && value >= min && value <= max;
  if (valid) result[index] = value;

  return result;
}

function describe(inputs: number[][]) {
  const hash = createHash('sha256');
  const row = Buffer.alloc(inputs[0]!.length * 8);
  for (const tuple of inputs) {
    tuple.forEach((value, index) => row.writeDoubleBE(value, index * 8));
    hash.update(row);
  }

  return { sha256: hash.digest('hex'), inputs };
}
