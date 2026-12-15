import assert from 'node:assert/strict';
import fc from 'fast-check';
import { createHash } from 'node:crypto';
import { mkdtemp, mkdir, realpath, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { tsImport } from 'tsx/esm/api';
import { installObservationHook, ObservationRecorder, type ObservationRequest } from '../src/observe-property.js';
import { encodeJsValue, ProtocolError } from '../src/js-value.js';
import {
  executeProperty,
  validateRequest,
  type FastCheckExecutionRequest,
  type FastCheckRunResult,
} from '../src/execute-property.js';

test('admitted coverage batches generated integers only and preserves the invocation count', async () => {
  const previous = process.env.USVM_BATCH_ADMITTED_COVERAGE;
  const snapshots: number[] = [];
  let resets = 0;
  const coverage = {
    admittedOnly: true,
    reset() { resets++; },
    admit(count = 1) { snapshots.push(count); },
    async write() {},
    async close() {},
  };

  try {
    process.env.USVM_BATCH_ADMITTED_COVERAGE = '1';
    await withPropertyModule(async sourceRoot => {
      const request = executionRequest(sourceRoot, 'alwaysTrue');
      request.numRuns = 1032;
      request.examples = [[encodeJsValue(3)]];

      const { result } = await executeProperty(request, coverage);

      assert.equal(result.numRuns, 1032);
      assert.equal(resets, 4);
      assert.deepEqual(snapshots, [1, 1, 1024, 6]);

      snapshots.length = 0;
      request.numRuns = 3;
      request.examples = [];

      const previousConfig = fc.readConfigureGlobal();
      const completed: number[] = [];
      fc.configureGlobal({ afterEach: () => { completed.push(snapshots.length); } });
      try {
        await executeProperty(request, coverage);
      } finally {
        fc.configureGlobal(previousConfig);
      }

      assert.deepEqual(completed, [1, 2, 3]);
      assert.deepEqual(snapshots, [1, 1, 1]);

      snapshots.length = 0;

      await executeProperty({ ...request, inputSampling: 'related-numbers' }, coverage);

      assert.deepEqual(snapshots, [1, 1, 1]);

      snapshots.length = 0;
      request.manifest.precondition = { ...request.manifest.predicate };

      await executeProperty(request, coverage);

      assert.deepEqual(snapshots, [1, 1, 1]);

      snapshots.length = 0;
      const asyncRequest = executionRequest(sourceRoot, 'asyncAlwaysTrue', { predicateExecutionKind: 'async' });
      asyncRequest.numRuns = 3;

      await executeProperty(asyncRequest, coverage);

      assert.deepEqual(snapshots, [1, 1, 1]);

      snapshots.length = 0;
      delete process.env.USVM_BATCH_ADMITTED_COVERAGE;
      const defaultRequest = executionRequest(sourceRoot, 'alwaysTrue');
      defaultRequest.numRuns = 3;

      await executeProperty(defaultRequest, coverage);

      assert.deepEqual(snapshots, [1, 1, 1]);
    });
  } finally {
    if (previous === undefined) delete process.env.USVM_BATCH_ADMITTED_COVERAGE;
    else process.env.USVM_BATCH_ADMITTED_COVERAGE = previous;
  }
});

test('private generation allowance must fit inside the operation timeout', () => {
  const request = executionRequest('/unused', 'alwaysTrue');

  for (const generationTimeoutMillis of [0, -1, 0.5, request.timeoutMillis + 1, Number.NaN]) {
    assert.throws(() => validateRequest({ ...request, generationTimeoutMillis }), (error: unknown) =>
      error instanceof ProtocolError && error.path === 'generationTimeoutMillis');
  }

  assert.equal(validateRequest({ ...request, generationTimeoutMillis: 1 }).generationTimeoutMillis, 1);
  assert.equal(validateRequest(request).generationTimeoutMillis, undefined);
});

test('private generation deadline is a positive finite epoch time', () => {
  const request = executionRequest('/unused', 'alwaysTrue');

  for (const generationDeadlineEpochMillis of [0, -1, 0.5, Number.MAX_SAFE_INTEGER + 1, Number.NaN, '1000']) {
    assert.throws(() => validateRequest({ ...request, generationDeadlineEpochMillis }), (error: unknown) =>
      error instanceof ProtocolError && error.path === 'generationDeadlineEpochMillis');
  }

  assert.equal(validateRequest({ ...request, generationDeadlineEpochMillis: 1 }).generationDeadlineEpochMillis, 1);
  assert.equal(validateRequest(request).generationDeadlineEpochMillis, undefined);
});

test('module preparation consumes the caller generation deadline', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const module = `
      Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 300);
      export function fails(_value: number): boolean { return false; }
    `;
    await writeFile(path.join(sourceRoot, 'properties.ts'), module);
    const request = executionRequest(sourceRoot, 'fails');

    const previous = fc.readConfigureGlobal();
    fc.configureGlobal({
      ...previous,
      seed: 2_147_483_648.5,
      randomType: () => { throw new Error('Unexpected fast-check generation'); },
    });
    try {
      const { result } = await executeProperty({
        ...request,
        seed: undefined,
        generationTimeoutMillis: request.timeoutMillis,
        generationDeadlineEpochMillis: Date.now() + 200,
        inputExportRequest: {
          sources: [{ module: 'properties.ts', sha256: createHash('sha256').update(module).digest('hex') }],
          maxInvocations: 10,
          maxArrayElements: 4,
          maxBytes: 4_096,
        },
      });

      assert.equal(result.failure?.kind, 'timeout');
      assert.equal(result.numRuns, 0);
      assert.equal(result.seed, result.seed | 0);
      assert.deepEqual(result.inputExport?.records, []);
    } finally {
      fc.configureGlobal(previous);
    }
  });
});

test('shrinking a named check does not switch to another violated check', async () => {
  await withPropertyModule(async (sourceRoot) => {
    await writeFile(path.join(sourceRoot, 'properties.ts'), `
      export function predicate(value: number) { return value < 0; }
      export function outcome(value: number) {
        if (value === 0) return { passed: false, checkId: 'zero', actual: value, expected: -1 };
        if (value > 0) return { passed: false, checkId: 'positive', actual: value, expected: -1 };
        return { passed: true, checkId: '', actual: true, expected: true };
      }
    `);
    const request = executionRequest(sourceRoot, 'predicate');
    request.manifest.predicate.checkResultExportName = 'outcome';
    request.examples = [[encodeJsValue(10)]];

    const result = (await executeProperty(request)).result;
    const replay = (await executeProperty({ ...request, seed: result.seed, replayPath: result.replayPath })).result;

    assert.equal(result.failure?.checkId, 'positive');
    assert.deepEqual(result.counterexample, [encodeJsValue(1)]);
    assert.deepEqual(replay.failure, result.failure);
    assert.deepEqual(replay.counterexample, result.counterexample);
  });
});

test('pinned fast-check callback shim preserves length assertion outcomes on bounded arrays', async () => {
  const fixture = path.resolve(
    path.dirname(fileURLToPath(import.meta.url)),
    '../../../src/test/resources/properties/real/ArrayArbitraryProperty.ts',
  );
  const property = await tsImport(fixture, import.meta.url) as {
    AssertionError: new (message: string) => Error;
    expect(values: number[]): { toHaveLength(expected: number): void };
    originalUniqueAssertion(values: number[]): void;
    originalUniqueOracle(values: number[]): boolean;
  };
  const cases = [[], [0], [0, 1], [1, 1], [0, 1, 0], [10, 9, 8, 7], [10, 10, 10, 10]];

  for (const values of cases) {
    const expected = values.length === new Set(values).size;

    if (expected) {
      assert.equal(property.originalUniqueAssertion(values), undefined);
      assert.equal(property.originalUniqueOracle(values), true);
    } else {
      assert.throws(() => property.originalUniqueAssertion(values), property.AssertionError);
      assert.throws(() => property.originalUniqueOracle(values), property.AssertionError);
    }
  }
});

test('assertion shim evaluates expected operand before reading actual length and preserves thrown values', async () => {
  const fixture = path.resolve(
    path.dirname(fileURLToPath(import.meta.url)),
    '../../../src/test/resources/properties/real/ArrayArbitraryProperty.ts',
  );
  const property = await tsImport(fixture, import.meta.url) as {
    expect(values: number[]): { toHaveLength(expected: number): void };
  };
  const order: string[] = [];
  const value = {
    get length(): number {
      order.push('actual');
      return 1;
    },
  } as number[];
  const expected = (): number => {
    order.push('expected');
    return 1;
  };

  property.expect(value).toHaveLength(expected());

  assert.deepEqual(order, ['expected', 'actual']);

  const thrown = new Error('length getter');
  const throwing = {
    get length(): number {
      throw thrown;
    },
  } as number[];

  assert.throws(() => property.expect(throwing).toHaveLength(1), (error) => error === thrown);
});

test('rejects array-index manifests that conflict with declared input domains before sampling', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const array = (minLength: number, maxLength: number) => ({
      kind: 'array',
      element: { kind: 'integer', min: 0, max: 1 },
      minLength,
      maxLength,
    });
    const invalidDomains = [
      [array(1, 3), { kind: 'integer', min: 99, max: 99 }],
      [array(0, 3), { kind: 'integer', min: 0, max: 2 }],
      [array(1, 33), { kind: 'integer', min: 0, max: 32 }],
    ];

    for (const inputDomains of invalidDomains) {
      const request = executionRequest(sourceRoot, 'alwaysTrue', { inputDomains });
      request.manifest.generator = {
        id: 'values.valid-index',
        kind: 'array-index',
        arrayInputIndex: 0,
        indexInputIndex: 1,
      };

      await assert.rejects(executeProperty(request), (error: unknown) =>
        error instanceof ProtocolError && error.path === 'manifest.generator');
    }
  });
});

test('bounded explicit observation preserves special values and refuses proxies, accessors, and aliases', () => {
  const request: ObservationRequest = {
    points: [{
      id: 'result',
      assertionId: 'assertion',
      operandId: 'result',
      source: { module: 'property.ts', line: 1, column: 1 },
      callSite: { module: 'property.ts', line: 1, column: 1 },
      kind: 'intermediate',
    }],
    sources: [{ module: 'property.ts', sha256: 'a'.repeat(64) }],
    maxInvocations: 2,
    maxPointsPerInvocation: 4,
    maxArrayElements: 4,
    maxBytes: 65_536,
  };
  const recorder = new ObservationRecorder('property', request);
  installObservationHook();
  const hook = (globalThis as Record<symbol, unknown>)[Symbol.for('org.usvm.ts.pbt.observe')] as
    (pointId: string, value: unknown) => unknown;
  const proxy = new Proxy([1], {});
  let getterCalls = 0;
  const accessor = [1];
  Object.defineProperty(accessor, '0', { get: () => { getterCalls += 1; return 1; } });
  const shared = [1];

  recorder.run([Number.NaN, -0], 'unknown', () => {
    assert.equal(hook('result', Number.POSITIVE_INFINITY), Number.POSITIVE_INFINITY);
    assert.equal(hook('result', proxy), proxy);
    assert.equal(hook('result', accessor), accessor);
    hook('result', [shared, shared]);
  });
  hook('result', 7);

  const [first] = recorder.result.invocations;
  assert.ok(first);
  assert.deepEqual(first.input.value, { kind: 'array', elements: [
    { kind: 'number', value: 'nan' },
    { kind: 'number', value: 'finite', bits: '8000000000000000' },
  ] });
  assert.deepEqual(first.points.map((event) => event.value.status),
    ['captured', 'unsupported', 'unsupported', 'unsupported']);
  assert.deepEqual(first.points.slice(1).map((event) => event.value.reason),
    ['proxy', 'accessor', 'alias-or-cycle']);
  assert.equal(getterCalls, 0);
  assert.equal(recorder.result.invocations.length, 1);
});

test('observation limits report dropped invocations and points without changing returned values', () => {
  const request: ObservationRequest = {
    points: [{
      id: 'point', assertionId: 'assertion', operandId: 'point',
      source: { module: 'property.ts', line: 1, column: 1 },
      callSite: { module: 'property.ts', line: 1, column: 1 },
      kind: 'intermediate',
    }],
    sources: [{ module: 'property.ts', sha256: 'a'.repeat(64) }],
    maxInvocations: 1,
    maxPointsPerInvocation: 1,
    maxArrayElements: 2,
    maxBytes: 1024,
  };
  const recorder = new ObservationRecorder('property', request);
  installObservationHook();
  const hook = (globalThis as Record<symbol, unknown>)[Symbol.for('org.usvm.ts.pbt.observe')] as
    (pointId: string, value: unknown) => unknown;

  recorder.run([1], 'unknown', () => {
    const large = 'x'.repeat(2048);
    assert.equal(hook('point', large), large);
    hook('point', 4);
  });
  recorder.run([2], 'unknown', () => hook('point', 5));

  assert.equal(recorder.result.invocations[0]?.input.status, 'captured');
  assert.equal(recorder.result.invocations[0]?.points[0]?.value.status, 'truncated');
  assert.equal(recorder.result.droppedPoints, 1);
  assert.equal(recorder.result.droppedInvocations, 1);
});

test('observation stops nested value traversal when the byte budget is exhausted', () => {
  const request: ObservationRequest = {
    points: [], sources: [], maxInvocations: 1, maxPointsPerInvocation: 1,
    maxArrayElements: 32, maxBytes: 1024,
  };
  const large = 'x'.repeat(262_144);
  let getterCalls = 0;
  const lateAccessor: unknown[] = [0];
  Object.defineProperty(lateAccessor, '0', {
    get: () => { getterCalls += 1; throw new Error('Observation invoked an accessor'); },
  });
  const values: unknown[] = [large, [[large], lateAccessor], [[large], Symbol('later unsupported value')]];

  for (const value of values) {
    const recorder = new ObservationRecorder('property', request);

    const returned = recorder.run([value], 'unknown', () => value);

    assert.equal(returned, value);
    assert.deepEqual(recorder.result.invocations[0]?.input, { status: 'truncated', reason: 'byte-budget' });
    assert.ok(Buffer.byteLength(JSON.stringify(recorder.result), 'utf8') <= request.maxBytes);
  }

  assert.equal(getterCalls, 0);
});

test('observation budgets JSON escapes and UTF-16 strings before building their encoding', () => {
  const request: ObservationRequest = {
    points: [], sources: [], maxInvocations: 1, maxPointsPerInvocation: 1,
    maxArrayElements: 4, maxBytes: 1024,
  };
  const fitting = ['x'.repeat(300), '\b\f\n\r\t"\\', 'é界😀', '\ud800x\udfff'];
  const oversized = ['\u0000'.repeat(300), '\ud800'.repeat(300), '\udfff'.repeat(300),
    '界'.repeat(300), '😀'.repeat(300)];

  for (const value of fitting) {
    const recorder = new ObservationRecorder('property', request);

    recorder.run([value], 'unknown', () => true);

    assert.deepEqual(recorder.result.invocations[0]?.input, { status: 'captured', value: encodeJsValue([value]) });
    assert.ok(Buffer.byteLength(JSON.stringify(recorder.result), 'utf8') <= request.maxBytes);
  }

  for (const value of oversized) {
    const recorder = new ObservationRecorder('property', request);

    recorder.run([value], 'unknown', () => true);

    assert.deepEqual(recorder.result.invocations[0]?.input, { status: 'truncated', reason: 'byte-budget' });
    assert.ok(Buffer.byteLength(JSON.stringify(recorder.result), 'utf8') <= request.maxBytes);
  }
});

test('observation does not invoke inherited toJSON inside the original predicate', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const cases = ['observesThrowingObjectToJson', 'observesThrowingArrayToJson',
      'observesSideEffectingObjectToJson', 'observesSideEffectingArrayToJson'];

    for (const exportName of cases) {
      const request = executionRequest(sourceRoot, exportName, { inputDomain: constantDomain(1) });
      request.numRuns = 1;
      request.examples = [[encodeJsValue(1)]];
      const baseline = await executeProperty(request);

      enableObservation(request);
      const observed = await executeProperty(request);

      const { observations, ...result } = observed.result;
      assert.equal(baseline.result.status, 'success', exportName);
      assert.deepEqual(semanticResult(result), semanticResult(baseline.result), exportName);
      assert.ok(observations);
      assert.equal(observations.invocations[0]?.points[0]?.value.status, 'captured', exportName);
      assert.deepEqual(observations.invocations[0]?.points[0]?.value.value, encodeJsValue([1]), exportName);
    }
  });
});

test('oversized observation identity and source metadata are rejected before importing the predicate', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const source = "throw new Error('predicate module was imported');\n" + PROPERTY_MODULE_SOURCE;
    await writeFile(path.join(sourceRoot, 'properties.ts'), source);
    const sourceHash = createHash('sha256').update(source).digest('hex');
    const emptyHash = createHash('sha256').update('').digest('hex');

    for (const oversized of ['identity', 'sources']) {
      const request = executionRequest(sourceRoot, 'alwaysTrue');
      enableObservation(request);
      const observation = request.observationRequest!;
      observation.maxBytes = 1024;
      observation.sources = [{ module: 'properties.ts', sha256: sourceHash }];
      if (oversized === 'identity') {
        request.manifest.propertyId = 'x'.repeat(2048);
      } else {
        for (let index = 0; index < 16; index += 1) {
          const module = `extra-${index}.ts`;
          await writeFile(path.join(sourceRoot, module), '');
          observation.sources.push({ module, sha256: emptyHash });
        }
      }

      await assert.rejects(executeProperty(request), (error: unknown) =>
        error instanceof ProtocolError && error.code === 'protocol.request.invalid'
          && error.path === 'observationRequest.maxBytes', oversized);
      assert.equal(request.manifest.propertyId, oversized === 'identity' ? 'x'.repeat(2048) : 'example.alwaysTrue');
    }
  });
});

test('the complete observation artifact stays within edge budgets after outcomes and drop counters grow', () => {
  installObservationHook();
  const hook = (globalThis as Record<symbol, unknown>)[Symbol.for('org.usvm.ts.pbt.observe')] as
    (pointId: string, value: unknown) => unknown;
  const propertyId = 'property.' + 'p'.repeat(256);
  const point = { module: 'property.ts', line: 1, column: 1 };
  let capturedPoints = 0;

  const requestWithBudget = (maxBytes: number): ObservationRequest => ({
    points: [{ id: 'point', assertionId: 'assertion', operandId: 'point',
      source: point, callSite: point, kind: 'intermediate' }],
    sources: [{ module: 'property.ts', sha256: 'a'.repeat(64) }],
    maxInvocations: 1, maxPointsPerInvocation: 1, maxArrayElements: 2, maxBytes,
  });
  const recordAndDrop = (recorder: ObservationRecorder): void => {
    recorder.run([1], 'explicit', () => {
      hook('point', 'x'.repeat(32));
      for (let index = 0; index < 10; index += 1) hook('point', index);
      recorder.finish('rejected', 'skipped');
    });
    for (let index = 0; index < 10; index += 1) recorder.run([index], 'generation', () => true);
  };
  const probe = new ObservationRecorder(propertyId, requestWithBudget(65_536));
  recordAndDrop(probe);
  const completeBytes = Buffer.byteLength(JSON.stringify(probe.result), 'utf8');

  for (let maxBytes = Math.max(1024, completeBytes - 64); maxBytes <= completeBytes + 64; maxBytes += 1) {
    const request = requestWithBudget(maxBytes);
    const recorder = new ObservationRecorder(propertyId, request);

    recordAndDrop(recorder);

    const artifact = recorder.result;
    const bytes = Buffer.byteLength(JSON.stringify(artifact), 'utf8');
    assert.ok(bytes <= maxBytes, `${bytes} bytes exceed the ${maxBytes} byte budget`);
    assert.equal(artifact.propertyId, propertyId);
    assert.deepEqual(artifact.verifiedSources, request.sources);
    assert.equal(artifact.invocations[0]?.admission, 'rejected');
    assert.equal(artifact.invocations[0]?.outcome, 'skipped');
    assert.equal(artifact.droppedInvocations, 10);
    assert.ok(artifact.droppedPoints >= 10);
    capturedPoints += artifact.invocations[0]?.points.length ?? 0;
  }

  assert.ok(capturedPoints > 0, 'The byte budget must still permit capture when a complete point fits');
});

test('repeated point occurrences and a numeric tested return stay distinct from predicate outcome', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const baselineRequest = executionRequest(sourceRoot, 'repeatedPoint');
    baselineRequest.examples = [[encodeJsValue(2)]];
    baselineRequest.numRuns = 1;
    const point = { module: 'properties.ts', line: 1, column: 1 };
    baselineRequest.manifest.assertions = [{
      id: 'loop-result', source: point, testedCall: point,
      operands: [{ id: 'input', source: point }, { id: 'step', source: point },
        { id: 'tested-return', source: point }],
    }];
    const observedRequest: FastCheckExecutionRequest = {
      ...baselineRequest,
      observationRequest: {
        points: [
          { id: 'input', assertionId: 'loop-result', operandId: 'input', source: point, callSite: point,
            kind: 'argument', inputIndex: 0 },
          { id: 'step', assertionId: 'loop-result', operandId: 'step', source: point, callSite: point,
            kind: 'intermediate' },
          { id: 'tested-return', assertionId: 'loop-result', operandId: 'tested-return',
            source: point, callSite: point, kind: 'return' },
        ],
        sources: [{ module: 'properties.ts', sha256: createHash('sha256').update(PROPERTY_MODULE_SOURCE).digest('hex') }],
        maxInvocations: 64, maxPointsPerInvocation: 8, maxArrayElements: 16, maxBytes: 65_536,
      },
    };

    const baseline = await executeProperty(baselineRequest);
    const observed = await executeProperty(observedRequest);

    const { observations, ...observedResult } = observed.result;
    assert.deepEqual(semanticResult(observedResult), semanticResult(baseline.result));
    assert.ok(observations);
    const first = observations.invocations[0];
    assert.ok(first);
    assert.equal(first.phase, 'explicit');
    assert.equal(first.outcome, 'false');
    assert.deepEqual(first.points.map((event) => [event.pointId, event.occurrence, event.eventOrdinal]), [
      ['input', 0, 0], ['step', 0, 1], ['step', 1, 2], ['step', 2, 3], ['tested-return', 0, 4],
    ]);
    assert.deepEqual(first.points.map((event) => event.value.value), [
      encodeJsValue(2), encodeJsValue(0), encodeJsValue(1), encodeJsValue(3), encodeJsValue(42),
    ]);
  });
});

test('observation preserves mutation, special values, throws, and short-circuit outcomes', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const nestedArray = { kind: 'array', element: { kind: 'array',
      element: { kind: 'integer', min: 1, max: 1 }, minLength: 1, maxLength: 1 },
      minLength: 1, maxLength: 1 };
    const cases = [
      { exportName: 'mutatesNestedArrayToObject', domain: nestedArray },
      { exportName: 'throwsInput', domain: constantDomain('thrown-value') },
      { exportName: 'recognizesNegativeZero', domain: constantDomain(-0) },
      { exportName: 'shortCircuitsObservation', domain: constantDomain(1) },
    ];
    const point = { module: 'properties.ts', line: 1, column: 1 };
    const sourceHash = createHash('sha256').update(PROPERTY_MODULE_SOURCE).digest('hex');

    for (const entry of cases) {
      const baselineRequest = executionRequest(sourceRoot, entry.exportName, { inputDomain: entry.domain });
      baselineRequest.numRuns = 1;
      baselineRequest.manifest.assertions = [{ id: 'case', source: point, testedCall: point,
        operands: [{ id: 'side-effect', source: point }] }];
      const observedRequest: FastCheckExecutionRequest = {
        ...baselineRequest,
        observationRequest: {
          points: [{ id: 'side-effect', assertionId: 'case', operandId: 'side-effect',
            source: point, callSite: point, kind: 'intermediate' }],
          sources: [{ module: 'properties.ts', sha256: sourceHash }],
          maxInvocations: 64, maxPointsPerInvocation: 8, maxArrayElements: 16, maxBytes: 65_536,
        },
      };

      const baseline = await executeProperty(baselineRequest);
      const observed = await executeProperty(observedRequest);

      const { observations, ...observedResult } = observed.result;
      assert.deepEqual(semanticResult(observedResult), semanticResult(baseline.result), entry.exportName);
      assert.ok(observations);
      assert.equal(observations.invocations[0]?.input.status, 'captured');
      if (entry.exportName === 'shortCircuitsObservation') {
        assert.equal(observations.invocations[0]?.points.length, 0);
      }
    }
  });
});

test('executes a synchronous TypeScript predicate with deterministic success details', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const request = executionRequest(sourceRoot, 'alwaysTrue');

    const first = await executeProperty(request);
    const second = await executeProperty(request);

    assert.equal(first.status, 'ok');
    assert.equal(first.result.status, 'success');
    assert.equal(first.result.seed, 42);
    assert.equal(first.result.numRuns, 20);
    assert.equal(first.result.counterexample, null);
    assert.deepEqual(semanticResult(first.result), semanticResult(second.result));
  });
});

test('returns a shrunk counterexample and replays it with the reported seed and path', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const first = await executeProperty(executionRequest(sourceRoot, 'isNegative'));

    assert.equal(first.result.status, 'failure');
    assert.equal(first.result.failure?.kind, 'property');
    assert.ok(first.result.counterexample);
    assert.ok(first.result.replayPath);

    const replay = await executeProperty({
      ...executionRequest(sourceRoot, 'isNegative'),
      replayPath: first.result.replayPath,
      seed: first.result.seed,
    });

    assert.deepEqual(replay.result.counterexample, first.result.counterexample);
    assert.equal(replay.result.replayPath, first.result.replayPath);
  });
});

test('supports asynchronous predicates and preconditions', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const request = executionRequest(sourceRoot, 'asyncAlwaysTrue', {
      predicateExecutionKind: 'async',
      precondition: {
        module: 'properties.ts',
        exportName: 'asyncIsOne',
        executionKind: 'async',
      },
      inputDomain: { kind: 'integer', min: 0, max: 1 },
    });

    const response = await executeProperty(request);

    assert.equal(response.result.status, 'success');
    assert.equal(response.result.numRuns, 20);
    assert.ok(response.result.numSkips > 0);
  });
});

test('classifies exhausted preconditions separately from property violations', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const request = executionRequest(sourceRoot, 'alwaysTrue', {
      precondition: {
        module: 'properties.ts',
        exportName: 'neverAccepts',
        executionKind: 'sync',
      },
    });
    request.numRuns = 1;

    const response = await executeProperty(request);

    assert.equal(response.result.status, 'failure');
    assert.equal(response.result.counterexample, null);
    assert.equal(response.result.failure?.kind, 'precondition-exhausted');
    assert.equal(response.result.failure?.errorName, 'PreconditionExhausted');
    assert.equal(
      response.result.failure?.message,
      'Property could not satisfy its precondition within the skip limit',
    );
  });
});

test('reports a throwing precondition as an execution error instead of a counterexample', async () => {
  const request = contractExecutionRequest('alwaysTrue', {
    preconditionExport: 'throwingPrecondition',
  });

  await assert.rejects(
    executeProperty(request),
    (error: unknown) => error instanceof ProtocolError
      && error.code === 'entrypoint.precondition.threw'
      && error.path === 'manifest.precondition'
      && error.diagnosticMessage === 'Property precondition threw a non-Error value: precondition exploded',
  );
});

test('reports a non-boolean precondition as an entry-point contract error', async () => {
  const request = contractExecutionRequest('alwaysTrue', {
    preconditionExport: 'nonBooleanPrecondition',
  });

  await assert.rejects(
    executeProperty(request),
    (error: unknown) => error instanceof ProtocolError
      && error.code === 'entrypoint.result.invalid'
      && error.path === 'manifest.precondition.result',
  );
});

test('keeps unprintable precondition exceptions classified as execution errors', async () => {
  const cases = [
    { exportName: 'throwingOpaquePrecondition', executionKind: 'sync' as const },
    { exportName: 'asyncThrowingOpaquePrecondition', executionKind: 'async' as const },
    { exportName: 'throwingUnprintableErrorPrecondition', executionKind: 'sync' as const },
    { exportName: 'asyncThrowingUnprintableErrorPrecondition', executionKind: 'async' as const },
    { exportName: 'throwingUnprintableNamePrecondition', executionKind: 'sync' as const },
  ];

  for (const { exportName, executionKind } of cases) {
    const request = contractExecutionRequest('alwaysTrue', {
      preconditionExport: exportName,
      preconditionExecutionKind: executionKind,
    });

    await assert.rejects(
      executeProperty(request),
      (error: unknown) => error instanceof ProtocolError
        && error.code === 'entrypoint.precondition.threw'
        && error.path === 'manifest.precondition',
    );
  }
});

test('keeps timeout-shaped predicate exceptions classified as property violations', async () => {
  const cases = [
    { exportName: 'throwingTimeoutMessagePredicate', executionKind: 'sync' as const },
    { exportName: 'asyncThrowingTimeoutMessagePredicate', executionKind: 'async' as const },
  ];

  for (const { exportName, executionKind } of cases) {
    const request = contractExecutionRequest(exportName, { predicateExecutionKind: executionKind });

    const response = await executeProperty(request);

    assert.equal(response.result.failure?.kind, 'property');
    assert.ok(response.result.counterexample);
    assert.equal(response.result.failure?.message, 'Property timeout: exceeded limit of 20 milliseconds');
  }
});

test('keeps hostile predicate exceptions classified as property violations', async () => {
  const cases = [
    { exportName: 'throwingOpaquePrecondition', executionKind: 'sync' as const },
    { exportName: 'asyncThrowingOpaquePrecondition', executionKind: 'async' as const },
    { exportName: 'throwingUnprintableErrorPrecondition', executionKind: 'sync' as const },
    { exportName: 'asyncThrowingUnprintableErrorPrecondition', executionKind: 'async' as const },
    { exportName: 'throwingUnprintableNamePrecondition', executionKind: 'sync' as const },
    { exportName: 'throwingFastCheckBrandedPredicate', executionKind: 'sync' as const },
    { exportName: 'asyncThrowingFastCheckBrandedPredicate', executionKind: 'async' as const },
    { exportName: 'throwingHostileProxyPredicate', executionKind: 'sync' as const },
  ];

  for (const { exportName, executionKind } of cases) {
    const request = contractExecutionRequest(exportName, { predicateExecutionKind: executionKind });

    const response = await executeProperty(request);

    assert.equal(response.result.failure?.kind, 'property');
    assert.ok(response.result.counterexample);
    assert.equal(typeof response.result.failure?.errorName, 'string');
    assert.equal(typeof response.result.failure?.message, 'string');
  }
});

test('keeps false, throwing, and assertion predicates classified as property violations', async () => {
  for (const predicateExport of ['falsePredicate', 'throwingPredicate', 'assertionPredicate']) {
    const response = await executeProperty(contractExecutionRequest(predicateExport));

    assert.equal(response.result.status, 'failure');
    assert.equal(response.result.failure?.kind, 'property');
    assert.ok(response.result.counterexample);
  }
});

test('reports a non-boolean predicate as an entry-point contract error', async () => {
  await assert.rejects(
    executeProperty(contractExecutionRequest('nonBooleanPredicate')),
    (error: unknown) => error instanceof ProtocolError
      && error.code === 'entrypoint.result.invalid'
      && error.path === 'manifest.predicate.result',
  );
});

test('preserves synchronous contract errors when shrinking reaches a regular violation', async () => {
  const cases = [
    {
      predicateExport: 'falsePredicate',
      preconditionExport: 'throwingWhenPositivePrecondition',
      expectedCode: 'entrypoint.precondition.threw',
      expectedPath: 'manifest.precondition',
    },
    {
      predicateExport: 'nonBooleanWhenPositivePredicate',
      expectedCode: 'entrypoint.result.invalid',
      expectedPath: 'manifest.predicate.result',
    },
  ];

  for (const contractCase of cases) {
    const request = contractExecutionRequest(contractCase.predicateExport, {
      inputDomains: [{ kind: 'integer', min: 0, max: 100 }],
      ...(contractCase.preconditionExport === undefined
        ? {}
        : { preconditionExport: contractCase.preconditionExport }),
    });
    request.examples = [[encodeJsValue(100)]];
    request.numRuns = 1;

    await assert.rejects(
      executeProperty(request),
      (error: unknown) => error instanceof ProtocolError
        && error.code === contractCase.expectedCode
        && error.path === contractCase.expectedPath,
    );
  }
});

test('preserves asynchronous contract errors when shrinking reaches a regular violation', async () => {
  const cases = [
    {
      predicateExport: 'falsePredicate',
      preconditionExport: 'asyncThrowingWhenPositivePrecondition',
      preconditionExecutionKind: 'async' as const,
      expectedCode: 'entrypoint.precondition.threw',
      expectedPath: 'manifest.precondition',
    },
    {
      predicateExport: 'asyncNonBooleanWhenPositivePredicate',
      predicateExecutionKind: 'async' as const,
      expectedCode: 'entrypoint.result.invalid',
      expectedPath: 'manifest.predicate.result',
    },
  ];

  for (const contractCase of cases) {
    const request = contractExecutionRequest(contractCase.predicateExport, {
      inputDomains: [{ kind: 'integer', min: 0, max: 100 }],
      ...(contractCase.predicateExecutionKind === undefined
        ? {}
        : { predicateExecutionKind: contractCase.predicateExecutionKind }),
      ...(contractCase.preconditionExport === undefined
        ? {}
        : { preconditionExport: contractCase.preconditionExport }),
      ...(contractCase.preconditionExecutionKind === undefined
        ? {}
        : { preconditionExecutionKind: contractCase.preconditionExecutionKind }),
    });
    request.examples = [[encodeJsValue(100)]];
    request.numRuns = 1;

    await assert.rejects(
      executeProperty(request),
      (error: unknown) => error instanceof ProtocolError
        && error.code === contractCase.expectedCode
        && error.path === contractCase.expectedPath,
    );
  }
});

test('preserves positional special values through one invocation', async () => {
  const request = contractExecutionRequest('recognizesSpecialValues', {
    inputDomains: [
      constantDomain(undefined),
      constantDomain(null),
      constantDomain(-0),
      constantDomain(Number.NaN),
      constantDomain(Number.POSITIVE_INFINITY),
      constantDomain(Number.NEGATIVE_INFINITY),
    ],
  });

  const response = await executeProperty(request);

  assert.equal(response.result.status, 'success');
});

test('isolates predicate mutation between explicit examples and generated samples', async () => {
  const request = contractExecutionRequest('isolatesPredicateMutation', {
    inputDomains: [{
      kind: 'array',
      element: { kind: 'integer', min: 1, max: 1 },
      minLength: 1,
      maxLength: 1,
    }],
  });
  request.examples = [[encodeJsValue([1])]];
  request.numRuns = 2;

  const response = await executeProperty(request);

  assert.equal(response.result.status, 'success');
  assert.equal(response.result.numRuns, 2);
});

test('shrinks and replays the unmodified sample after predicate-local mutation', async () => {
  const arrayDomain = {
    kind: 'array',
    element: { kind: 'integer', min: -10, max: 10 },
    minLength: 1,
    maxLength: 3,
  };
  const request = contractExecutionRequest('mutatesAndFails', {
    inputDomains: [arrayDomain],
  });

  const first = await executeProperty(request);
  const replay = await executeProperty({
    ...request,
    replayPath: first.result.replayPath ?? undefined,
    seed: first.result.seed,
  });

  assert.equal(first.result.status, 'failure');
  assert.ok(first.result.numShrinks > 0);
  assert.notDeepEqual(first.result.counterexample, [encodeJsValue([999])]);
  assert.deepEqual(replay.result.counterexample, first.result.counterexample);
});

test('executes explicit examples through the same predicate', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const request = executionRequest(sourceRoot, 'isNotSeven');
    request.examples = [[encodeJsValue(7)]];

    const response = await executeProperty(request);

    assert.equal(response.result.status, 'failure');
    assert.deepEqual(response.result.counterexample, [encodeJsValue(7)]);
  });
});

test('reports asynchronous predicate timeout as a structured timeout failure', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const request = executionRequest(sourceRoot, 'neverCompletes', {
      predicateExecutionKind: 'async',
    });
    request.timeoutMillis = 20;
    request.numRuns = 1;

    const response = await executeProperty(request);

    assert.equal(response.result.status, 'failure');
    assert.equal(response.result.failure?.kind, 'timeout');
    assert.equal(response.result.counterexample, null);
  });
});

test('an interrupted asynchronous observation keeps an explicit pending state', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const request = executionRequest(sourceRoot, 'neverCompletes', { predicateExecutionKind: 'async' });
    const point = { module: 'properties.ts', line: 1, column: 1 };
    request.manifest.assertions = [{ id: 'timeout', source: point, testedCall: point,
      operands: [{ id: 'unreached', source: point }] }];
    request.observationRequest = {
      points: [{ id: 'unreached', assertionId: 'timeout', operandId: 'unreached',
        source: point, callSite: point, kind: 'intermediate' }],
      sources: [{ module: 'properties.ts', sha256: createHash('sha256').update(PROPERTY_MODULE_SOURCE).digest('hex') }],
      maxInvocations: 1, maxPointsPerInvocation: 1, maxArrayElements: 4, maxBytes: 4096,
    };
    request.timeoutMillis = 20;
    request.numRuns = 1;

    const result = await executeProperty(request);

    assert.equal(result.result.failure?.kind, 'timeout');
    assert.equal(result.result.observations?.invocations[0]?.admission, 'pending');
    assert.equal(result.result.observations?.invocations[0]?.outcome, 'pending');
  });
});

test('keeps a counterexample classified as a property failure when shrinking is interrupted', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const request = executionRequest(sourceRoot, 'slowFailure', {
      inputDomain: {
        kind: 'array',
        element: { kind: 'integer', min: -100, max: 100 },
        minLength: 50,
        maxLength: 100,
      },
    });
    request.timeoutMillis = 40;
    request.numRuns = 100;

    const response = await executeProperty(request);

    assert.equal(response.result.status, 'failure');
    assert.ok(response.result.counterexample);
    assert.equal(response.result.failure?.kind, 'property');
  });
});

test('reports the original nested array when the predicate mutates its invocation to an object', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const originalValue = [[1]];
    const request = executionRequest(sourceRoot, 'mutatesNestedArrayToObject', {
      inputDomain: {
        kind: 'array',
        element: {
          kind: 'array',
          element: { kind: 'integer', min: 1, max: 1 },
          minLength: 1,
          maxLength: 1,
        },
        minLength: 1,
        maxLength: 1,
      },
    });

    const response = await executeProperty(request);

    assert.equal(response.result.status, 'failure');
    assert.deepEqual(response.result.counterexample, [encodeJsValue(originalValue)]);
  });
});

test('reports and replays the original plain object after nested mutation', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const originalValue = { nested: { score: 1 } };
    const request = executionRequest(sourceRoot, 'mutatesNestedObject', {
      inputDomain: { kind: 'object', fields: {
        nested: { kind: 'object', fields: { score: { kind: 'integer', min: 1, max: 1 } } },
      } },
    });
    request.examples = [[encodeJsValue(originalValue)]];
    enableObservation(request);

    const response = await executeProperty(request);
    const replay = await executeProperty({
      ...request,
      replayPath: response.result.replayPath ?? undefined,
      seed: response.result.seed,
    });

    assert.equal(response.result.status, 'failure');
    assert.deepEqual(response.result.counterexample, [encodeJsValue(originalValue)]);
    assert.deepEqual(response.result.observations?.invocations[0]?.input,
      { status: 'captured', value: encodeJsValue([originalValue]) });
    assert.deepEqual(replay.result.counterexample, response.result.counterexample);
  });
});

test('reports and replays the original array when the predicate creates a cycle', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const originalValue = [1];
    const request = executionRequest(sourceRoot, 'mutatesArrayToCycle', {
      inputDomain: {
        kind: 'array',
        element: { kind: 'integer', min: 1, max: 1 },
        minLength: 1,
        maxLength: 1,
      },
    });

    const first = await executeProperty(request);
    assert.ok(first.result.replayPath);

    const replay = await executeProperty({
      ...request,
      replayPath: first.result.replayPath,
      seed: first.result.seed,
    });

    assert.equal(first.result.status, 'failure');
    assert.deepEqual(first.result.counterexample, [encodeJsValue(originalValue)]);
    assert.deepEqual(replay.result.counterexample, first.result.counterexample);
  });
});

test('preserves non-Error thrown values including falsy primitives', async () => {
  await withPropertyModule(async (sourceRoot) => {
    const cases = ['boom', '', 0, false, null, undefined] as const;

    for (const thrownValue of cases) {
      const request = executionRequest(sourceRoot, 'throwsInput', {
        inputDomain: { kind: 'constant', value: encodeJsValue(thrownValue) },
      });

      const response = await executeProperty(request);

      assert.equal(response.result.status, 'failure');
      assert.equal(response.result.failure?.errorName, 'ThrownValue');
      assert.equal(response.result.failure?.message, String(thrownValue));
    }
  });
});

interface RequestOverrides {
  predicateExecutionKind?: 'sync' | 'async';
  precondition?: FastCheckExecutionRequest['manifest']['precondition'];
  inputDomain?: unknown;
  inputDomains?: unknown[];
}

function executionRequest(
  sourceRoot: string,
  predicateExport: string,
  overrides: RequestOverrides = {},
): FastCheckExecutionRequest {
  const inputDomains = overrides.inputDomains ?? [
    overrides.inputDomain ?? { kind: 'integer', min: -10, max: 10 },
  ];
  const manifest: FastCheckExecutionRequest['manifest'] = {
    propertyId: `example.${predicateExport}`,
    inputs: inputDomains.map((domain, index) => ({ name: `argument${index}`, domain })),
    predicate: {
      module: 'properties.ts',
      exportName: predicateExport,
      executionKind: overrides.predicateExecutionKind ?? 'sync',
    },
  };

  if (overrides.precondition !== undefined) manifest.precondition = overrides.precondition;

  return {
    manifest,
    sourceRoots: [sourceRoot],
    seed: 42,
    numRuns: 20,
    timeoutMillis: 1_000,
    examples: [],
  };
}

interface ContractRequestOverrides {
  preconditionExport?: string;
  preconditionExecutionKind?: 'sync' | 'async';
  predicateExecutionKind?: 'sync' | 'async';
  inputDomains?: unknown[];
}

function contractExecutionRequest(
  predicateExport: string,
  overrides: ContractRequestOverrides = {},
): FastCheckExecutionRequest {
  const requestOverrides: RequestOverrides = {};
  if (overrides.inputDomains !== undefined) requestOverrides.inputDomains = overrides.inputDomains;
  if (overrides.predicateExecutionKind !== undefined) {
    requestOverrides.predicateExecutionKind = overrides.predicateExecutionKind;
  }

  const request = executionRequest(CONTRACT_SOURCE_ROOT, predicateExport, requestOverrides);
  request.manifest.predicate.module = CONTRACT_MODULE;

  if (overrides.preconditionExport !== undefined) {
    request.manifest.precondition = {
      module: CONTRACT_MODULE,
      exportName: overrides.preconditionExport,
      executionKind: overrides.preconditionExecutionKind ?? 'sync',
    };
  }

  return request;
}

function constantDomain(value: unknown): unknown {
  return { kind: 'constant', value: encodeJsValue(value) };
}

function enableObservation(request: FastCheckExecutionRequest): void {
  const point = { module: 'properties.ts', line: 1, column: 1 };
  request.manifest.assertions = [{ id: 'case', source: point, testedCall: point,
    operands: [{ id: 'side-effect', source: point }] }];
  request.observationRequest = {
    points: [{ id: 'side-effect', assertionId: 'case', operandId: 'side-effect',
      source: point, callSite: point, kind: 'intermediate' }],
    sources: [{ module: 'properties.ts', sha256: createHash('sha256').update(PROPERTY_MODULE_SOURCE).digest('hex') }],
    maxInvocations: 64, maxPointsPerInvocation: 8, maxArrayElements: 16, maxBytes: 65_536,
  };
}

async function withPropertyModule(block: (sourceRoot: string) => Promise<void>): Promise<void> {
  const workspace = await realpath(await mkdtemp(path.join(tmpdir(), 'usvm-execute-property-')));
  const sourceRoot = path.join(workspace, 'src');

  await mkdir(sourceRoot);
  await writeFile(path.join(sourceRoot, 'properties.ts'), PROPERTY_MODULE_SOURCE);

  try {
    await block(sourceRoot);
  } finally {
    await rm(workspace, { recursive: true, force: true });
  }
}

function semanticResult(result: FastCheckRunResult): Omit<FastCheckRunResult, 'executionTimeMillis'> {
  const { executionTimeMillis: _executionTimeMillis, ...semantic } = result;

  return semantic;
}

const PROPERTY_MODULE_SOURCE = `
export function alwaysTrue(_value: number): boolean { return true; }
export function isNegative(value: number): boolean { return value < 0; }
export async function asyncAlwaysTrue(_value: number): Promise<boolean> { return true; }
export async function asyncIsOne(value: number): Promise<boolean> { return value === 1; }
export function neverAccepts(_value: number): boolean { return false; }
export function isNotSeven(value: number): boolean { return value !== 7; }

export function slowFailure(_value: number[]): boolean {
  const deadline = Date.now() + 10;
  while (Date.now() < deadline) {}

  return false;
}

export async function neverCompletes(_value: number): Promise<boolean> {
  await new Promise<never>(() => undefined);

  return true;
}

export function mutatesNestedArrayToObject(value: unknown[][]): boolean {
  value[0]![0] = {};

  return false;
}

export function mutatesNestedObject(value: { nested: { score: number } }): boolean {
  value.nested.score = 2;

  return false;
}

export function mutatesArrayToCycle(value: unknown[]): boolean {
  value[0] = value;

  return false;
}

export function throwsInput(value: unknown): never {
  throw value;
}

export function recognizesNegativeZero(value: number): boolean {
  return Object.is(value, -0);
}

export function shortCircuitsObservation(_value: number): boolean {
  const hook = (globalThis as Record<symbol, unknown>)[Symbol.for('org.usvm.ts.pbt.observe')];
  const skipped = false && typeof hook === 'function' && Boolean((hook as (id: string, value: number) => number)('side-effect', 1));

  return skipped === false;
}

export function repeatedPoint(value: number): boolean {
  const hook = (globalThis as Record<symbol, unknown>)[Symbol.for('org.usvm.ts.pbt.observe')];
  if (typeof hook === 'function') (hook as (id: string, result: number) => void)('input', value);
  let total = 0;
  for (let index = 0; index < 3; index += 1) {
    total += index;
    if (typeof hook === 'function') (hook as (id: string, result: number) => void)('step', total);
  }
  const testedReturn = (() => 42)();
  if (typeof hook === 'function') (hook as (id: string, result: number) => void)('tested-return', testedReturn);

  return value !== 2;
}

function observesInheritedToJson(value: number, arrayPrototype: boolean, throwing: boolean): boolean {
  const prototype = arrayPrototype ? Array.prototype : Object.prototype;
  const descriptor = Object.getOwnPropertyDescriptor(prototype, 'toJSON');
  let serialized = 0;
  Object.defineProperty(prototype, 'toJSON', { configurable: true, value: () => {
    serialized += 1;
    if (throwing) throw new Error('observation called user toJSON');
    return null;
  } });

  try {
    const values = [value];
    const hook = (globalThis as Record<symbol, unknown>)[Symbol.for('org.usvm.ts.pbt.observe')];
    const observed = typeof hook === 'function' ? hook('side-effect', values) : values;

    return observed === values && serialized === 0;
  } finally {
    if (descriptor === undefined) delete (prototype as { toJSON?: unknown }).toJSON;
    else Object.defineProperty(prototype, 'toJSON', descriptor);
  }
}

export function observesThrowingObjectToJson(value: number): boolean {
  return observesInheritedToJson(value, false, true);
}

export function observesThrowingArrayToJson(value: number): boolean {
  return observesInheritedToJson(value, true, true);
}

export function observesSideEffectingObjectToJson(value: number): boolean {
  return observesInheritedToJson(value, false, false);
}

export function observesSideEffectingArrayToJson(value: number): boolean {
  return observesInheritedToJson(value, true, false);
}
`.trimStart();

const CONTRACT_SOURCE_ROOT = fileURLToPath(new URL('../../../src/test/resources/', import.meta.url));
const CONTRACT_MODULE = 'properties/contract/PropertyExecutionContract.ts';
