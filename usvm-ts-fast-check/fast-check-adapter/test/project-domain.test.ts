import assert from 'node:assert/strict';
import test from 'node:test';
import fc from 'fast-check';
import {
  projectDomain,
  projectionCapability,
} from '../src/project-domain.js';
import { buildPropertyArbitrary } from '../src/property-arbitrary.js';

test('joint array-index generator keeps index within the generated array', () => {
  const arbitrary = buildPropertyArbitrary({
    propertyId: 'example.array-index',
    predicate: { module: 'example.ts', exportName: 'property', executionKind: 'sync' },
    inputs: [
      { name: 'values', domain: { kind: 'array', element: { kind: 'integer', min: 0, max: 2 }, minLength: 1, maxLength: 4 } },
      { name: 'index', domain: { kind: 'integer', min: 0, max: 3 } },
    ],
    generator: { id: 'values.valid-index', kind: 'array-index', arrayInputIndex: 0, indexInputIndex: 1 },
  });

  const samples = fc.sample(arbitrary, { seed: 42, numRuns: 100 });

  assert.ok(samples.every(([values, index]) => Array.isArray(values)
    && typeof index === 'number' && Number.isInteger(index) && index >= 0 && index < values.length));
  assert.ok(samples.some(([values, index]) => Array.isArray(values) && values.length > 1 && index === 1));
});

test('related numeric input sampling preserves domain bounds and nondeterministic support', () => {
  const manifest = {
    propertyId: 'example.related-numbers',
    predicate: { module: 'example.ts', exportName: 'property', executionKind: 'sync' as const },
    inputs: [
      { name: 'a', domain: { kind: 'integer', min: 100, max: 110 } },
      { name: 'b', domain: { kind: 'integer', min: 101, max: 120 } },
      { name: 'c', domain: { kind: 'integer', min: 101, max: 130 } },
      { name: 'flag', domain: { kind: 'boolean' } },
    ],
  };
  const arbitrary = buildPropertyArbitrary(manifest, 'related-numbers');
  const sampling = { seed: 57, numRuns: 400 };

  const samples = fc.sample(arbitrary, sampling);

  assert.deepEqual(samples, fc.sample(arbitrary, sampling));
  assert.ok(samples.every(([a, b, c, flag]) =>
    boundedInteger(a, 100, 110) && boundedInteger(b, 101, 120)
    && boundedInteger(c, 101, 130) && typeof flag === 'boolean'));
  assert.ok(samples.some(([a, b, c]) => a === b && b === c));
  assert.ok(samples.some(([a, b]) => typeof a === 'number' && b === a + 1));
  assert.ok(samples.some(([a]) => a === 100));
  assert.ok(samples.some(([, b]) => b === 120));
  assert.ok(samples.some(([, , c]) => c === 130));
  assert.ok(samples.some(([, , , flag]) => flag === false));
  assert.ok(samples.some(([, , , flag]) => flag === true));
});

test('source neighbors can change one coordinate when the domains have no shared literal', () => {
  const manifest = {
    propertyId: 'example.disjoint',
    predicate: { module: 'example.ts', exportName: 'property', executionKind: 'sync' as const },
    inputs: [
      { name: 'a', domain: { kind: 'integer', min: 1, max: 100_000 } },
      { name: 'flag', domain: { kind: 'boolean' } },
      { name: 'b', domain: { kind: 'integer', min: -100_000, max: -1 } },
    ],
  };
  const arbitrary = buildPropertyArbitrary(manifest, 'source-neighbors', [0, 12_345, 802.5, 999_999]);
  const options = { seed: 37, numRuns: 500 };

  const samples = fc.sample(arbitrary, options);

  assert.deepEqual(samples, fc.sample(arbitrary, options));
  assert.ok(samples.every(([a, flag, b]) => boundedInteger(a, 1, 100_000)
    && typeof flag === 'boolean' && boundedInteger(b, -100_000, -1)));
  for (const value of [12_344, 12_345, 12_346]) {
    assert.ok(samples.some(([a]) => a === value));
    assert.ok(samples.some(([, , b]) => b === -value));
  }
});

test('wide numeric signatures sample overlapping and disjoint domains within their bounds', () => {
  const width = 256;
  const manifest = {
    propertyId: 'example.wide-related-numbers',
    predicate: { module: 'example.ts', exportName: 'property', executionKind: 'sync' as const },
    inputs: Array.from({ length: width }, (_, index) => ({
      name: `value${index}`,
      domain: index % 2 === 0
        ? { kind: 'integer', min: 1000, max: 900_000_000 }
        : { kind: 'integer', min: -900_000_000, max: -1000 },
    })),
  };
  const arbitrary = buildPropertyArbitrary(manifest, 'related-numbers');
  const options = { seed: 736, numRuns: 100 };
  const samples = fc.sample(arbitrary, options);

  assert.deepEqual(samples, fc.sample(arbitrary, options));
  assert.ok(samples.every((sample) => sample.length === width && sample.every((value, index) => {
    const { min, max } = manifest.inputs[index]!.domain;
    return boundedInteger(value, min, max);
  })));

  const related = (values: unknown[]): boolean => {
    const seen = new Set<number>();
    for (const value of values) {
      if (typeof value !== 'number') continue;
      if (seen.has(value) && Math.abs(value) > 1_000_000 && Math.abs(value) < 899_999_990) return true;
      seen.add(value);
    }
    return false;
  };
  const result = fc.check(fc.property(arbitrary, (values) => !related(values)), options);
  assert.equal(result.failed, true);
  const replay = fc.check(fc.property(arbitrary, (values) => !related(values)), {
    seed: result.seed, path: result.counterexamplePath!, numRuns: options.numRuns,
  });
  assert.deepEqual(replay.counterexample, result.counterexample);
});

test('integer offsets respect fractional boundaries and preserve original floating-point values', () => {
  const manifest = {
    propertyId: 'example.related-fractional-bounds',
    predicate: { module: 'example.ts', exportName: 'property', executionKind: 'sync' as const },
    inputs: [
      { name: 'a', domain: { kind: 'integer', min: -2, max: 2 } },
      {
        name: 'b',
        domain: { kind: 'number', min: taggedNumber(Number.MIN_VALUE), max: taggedNumber(1), allowNaN: false },
      },
      {
        name: 'c',
        domain: {
          kind: 'number', min: { value: 'negative-infinity' }, max: { value: 'positive-infinity' }, allowNaN: true,
        },
      },
    ],
  };

  const samples = fc.sample(buildPropertyArbitrary(manifest, 'related-numbers'), { seed: 28, numRuns: 500 });

  assert.ok(samples.every(([a, b]) =>
    boundedInteger(a, -2, 2) && typeof b === 'number' && b >= Number.MIN_VALUE && b <= 1));
  assert.ok(samples.some(([, b]) => typeof b === 'number' && b > 0 && b < 1));
  assert.ok(samples.some(([, , c]) => Number.isNaN(c)));
  assert.ok(samples.some(([, , c]) => Object.is(c, -0)));
});

function boundedInteger(value: unknown, min: number, max: number): boolean {
  return typeof value === 'number' && Number.isInteger(value) && value >= min && value <= max;
}

test('bounded integers use a real fast-check arbitrary', () => {
  const samples = sample({ kind: 'integer', min: -3, max: 7 });

  assert.ok(samples.every(
    (value) => typeof value === 'number' && Number.isInteger(value) && value >= -3 && value <= 7,
  ));
});

test('strings are arbitrary UTF-16 code-unit sequences with declared lengths', () => {
  const samples = sample({ kind: 'string', minLength: 2, maxLength: 4 });

  assert.ok(samples.every(
    (value) => typeof value === 'string' && value.length >= 2 && value.length <= 4,
  ));
});

test('unbounded numbers include ECMAScript special values', () => {
  const samples = sample(
    {
      kind: 'number',
      min: { value: 'negative-infinity' },
      max: { value: 'positive-infinity' },
      allowNaN: true,
    },
    500,
  );

  assert.ok(samples.some((value) => typeof value === 'number' && Number.isNaN(value)));
  assert.ok(samples.includes(Number.NEGATIVE_INFINITY));
  assert.ok(samples.includes(Number.POSITIVE_INFINITY));
  assert.ok(samples.some((value) => typeof value === 'number' && Object.is(value, -0)));
});

test('bounded numbers exclude NaN and values outside their inclusive bounds', () => {
  const samples = sample({
    kind: 'number',
    min: taggedNumber(-1.5),
    max: taggedNumber(2.5),
    allowNaN: false,
  });

  assert.ok(samples.every(
    (value) => typeof value === 'number' && !Number.isNaN(value) && value >= -1.5 && value <= 2.5,
  ));
});

test('singleton infinity ranges project without an empty finite arbitrary', () => {
  const bounds: Array<readonly [unknown, number]> = [
    [{ value: 'negative-infinity' }, Number.NEGATIVE_INFINITY],
    [{ value: 'positive-infinity' }, Number.POSITIVE_INFINITY],
  ];

  for (const [bound, expected] of bounds) {
    const samples = sample({
      kind: 'number',
      min: bound,
      max: bound,
      allowNaN: false,
    });

    assert.ok(samples.every((value) => value === expected));
  }
});

interface ProjectionCase {
  name: string;
  domain: unknown;
  matches: (value: unknown) => boolean;
}

const projectionCases: ProjectionCase[] = [
  {
    name: 'plain object',
    domain: { kind: 'object', fields: { score: { kind: 'integer', min: 0, max: 3 }, enabled: { kind: 'boolean' } } },
    matches: (value) => {
      if (value === null || typeof value !== 'object' || Array.isArray(value)) return false;
      const fields = value as Record<string, unknown>;
      return Object.getPrototypeOf(value) === Object.prototype
        && typeof fields.enabled === 'boolean' && typeof fields.score === 'number'
        && fields.score >= 0 && fields.score <= 3;
    },
  },
  {
    name: 'boolean',
    domain: { kind: 'boolean' },
    matches: (value) => typeof value === 'boolean',
  },
  {
    name: 'constant -0',
    domain: { kind: 'constant', value: { kind: 'number', value: 'finite', bits: '8000000000000000' } },
    matches: (value) => Object.is(value, -0),
  },
  {
    name: 'optional undefined',
    domain: { kind: 'optional', value: { kind: 'integer', min: -2, max: 2 }, nil: { kind: 'undefined' } },
    matches: (value) => value === undefined
      || (typeof value === 'number' && Number.isInteger(value) && value >= -2 && value <= 2),
  },
  {
    name: 'optional null',
    domain: { kind: 'optional', value: { kind: 'boolean' }, nil: { kind: 'null' } },
    matches: (value) => value === null || typeof value === 'boolean',
  },
  {
    name: 'tuple',
    domain: { kind: 'tuple', elements: [{ kind: 'boolean' }, { kind: 'integer', min: 0, max: 3 }] },
    matches: (value) => Array.isArray(value)
      && value.length === 2
      && typeof value[0] === 'boolean',
  },
  {
    name: 'nested array',
    domain: {
      kind: 'array',
      element: { kind: 'array', element: { kind: 'integer', min: 0, max: 3 }, minLength: 1, maxLength: 2 },
      minLength: 1,
      maxLength: 4,
    },
    matches: (value) => Array.isArray(value)
      && value.length >= 1
      && value.length <= 4
      && value.every((inner: unknown) => Array.isArray(inner) && inner.length >= 1 && inner.length <= 2),
  },
];

for (const { name, domain, matches } of projectionCases) {
  test(`${name} projects to values satisfying the common domain`, () => {
    assert.ok(sample(domain).every(matches));
  });
}

test('fast-check capability is exact for supported recursive domains', () => {
  assert.deepEqual(
    projectionCapability({
      kind: 'array',
      element: { kind: 'tuple', elements: [{ kind: 'boolean' }, { kind: 'string', minLength: 0, maxLength: 3 }] },
      minLength: 0,
      maxLength: 2,
    }),
    {
      level: 'exact',
      diagnostics: [],
    },
  );
});

test('unknown domain kinds are rejected and reported as unsupported', () => {
  assert.throws(() => projectDomain({ kind: 'symbol' }), /domain\.kind\.unknown/);

  assert.deepEqual(
    projectionCapability({ kind: 'symbol' }, 'inputs[0].domain'),
    {
      level: 'unsupported',
      diagnostics: [{
        code: 'domain.kind.unknown',
        message: 'Unknown property domain kind: symbol',
        path: 'inputs[0].domain',
      }],
    },
  );
});

test('constant domains reject composite values consistently with the Kotlin model', () => {
  const domain = {
    kind: 'constant',
    value: {
      kind: 'array',
      elements: [{ kind: 'number', value: 'finite', bits: '3ff0000000000000' }],
    },
  };

  assert.throws(() => projectDomain(domain), /domain\.constant\.unsupported/);
  assert.deepEqual(
    projectionCapability(domain, 'inputs[0].domain'),
    {
      level: 'unsupported',
      diagnostics: [{
        code: 'domain.constant.unsupported',
        message: 'Constant domains support JavaScript primitives only',
        path: 'inputs[0].domain',
      }],
    },
  );
});

function sample(domain: unknown, numRuns = 100): unknown[] {
  return fc.sample(projectDomain(domain), { seed: 42, numRuns });
}

function taggedNumber(value: number): { value: 'finite'; bits: string } {
  const buffer = new ArrayBuffer(8);
  const view = new DataView(buffer);

  view.setFloat64(0, value, false);

  return { value: 'finite', bits: view.getBigUint64(0, false).toString(16).padStart(16, '0') };
}


test('plain object domains reject unsafe keys and oversized shapes', () => {
  const invalidFields = [
    Object.fromEntries([['__proto__', { kind: 'boolean' }]]),
    Object.fromEntries(Array.from({ length: 33 }, (_, index) => [`x${index}`, { kind: 'boolean' }])),
  ];

  for (const fields of invalidFields) {
    assert.throws(() => projectDomain({ kind: 'object', fields }), /domain\.object\.fields/);
  }
  assert.throws(() => projectDomain({ kind: 'constant', value: { kind: 'object', fields: {} } }),
    /domain\.constant\.unsupported/);
});
