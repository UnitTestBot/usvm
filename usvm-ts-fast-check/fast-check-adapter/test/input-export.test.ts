import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtemp, realpath, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { executeProperty, invokePropertyOnce } from '../src/execute-property.js';
import { encodeJsValue, ProtocolError } from '../src/js-value.js';
import { InputExportRecorder, validateInputExportRequest } from '../src/input-export.js';

const source = `export async function delayed(value: number): Promise<boolean> {
  await new Promise(resolve => setTimeout(resolve, 100)); return true;
}`;

function request(sourceRoot: string) {
  return {
    manifest: { propertyId: 'input.late', inputs: [{ name: 'value', domain: { kind: 'integer', min: 0, max: 1 } }],
      predicate: { module: 'properties.ts', exportName: 'delayed', executionKind: 'async' as const } },
    sourceRoots: [sourceRoot], seed: 37, numRuns: 1, timeoutMillis: 10, examples: [],
    inputExportRequest: { sources: [{ module: 'properties.ts', sha256: createHash('sha256').update(source).digest('hex') }],
      maxInvocations: 100, maxBytes: 65_536, maxArrayElements: 16 },
  };
}

test('a late asynchronous outcome cannot rewrite the already published input receipt', async () => {
  const base = request('/unused');
  const options = { ...base.inputExportRequest, recordInputTiming: true };
  const recorder = new InputExportRecorder(base.manifest.propertyId, options, performance.now());
  let finish!: (result: boolean) => void;
  const pending = new Promise<boolean>(resolve => { finish = resolve; });
  const predicate = { executionKind: 'async' as const, invoke: () => pending };

  // Publish while the invocation is pending, independent of fast-check's timeout scheduling.
  const invocation = invokePropertyOnce([1], predicate, undefined, undefined, 'generation', undefined, undefined, recorder);
  const receipt = recorder.result;

  assert.equal(receipt.pendingInvocations, 1);
  assert.equal(receipt.records[0]?.outcome, 'pending');
  assert.equal(receipt.records[0]?.admittedAtMillis, undefined);

  finish(true);
  await invocation;

  const completed = recorder.result;
  assert.equal(completed.pendingInvocations, 0);
  assert.equal(completed.records[0]?.outcome, 'holds');
  assert.ok(Number.isInteger(completed.records[0]?.admittedAtMillis));
  assert.equal(receipt.pendingInvocations, 1);
  assert.equal(receipt.records[0]?.outcome, 'pending');
  assert.equal(receipt.records[0]?.admittedAtMillis, undefined);
});

test('input export rejects invalid wire bounds and source identities before loading the property', async () => {
  const invalid = [
    { ...request('/missing').inputExportRequest, recordInputTiming: 'true' },
    { ...request('/missing').inputExportRequest, recordInputTiming: null },
    { ...request('/missing').inputExportRequest, maxBytes: 64 * 1024 * 1024 + 1 },
    { ...request('/missing').inputExportRequest, maxInvocations: 100_001 },
    { ...request('/missing').inputExportRequest, sources: [null] },
    { ...request('/missing').inputExportRequest, sources: [{ module: 'other.ts', sha256: '0'.repeat(64) }] },
  ];
  for (const inputExportRequest of invalid) {
    await assert.rejects(executeProperty({ ...request('/missing'), inputExportRequest }),
      error => error instanceof ProtocolError && error.code === 'protocol.request.invalid');
  }
});

test('timing preserves the input sequence and records entry after each asynchronous precondition', async () => {
  const directory = await realpath(await mkdtemp(path.join(tmpdir(), 'usvm-input-export-')));
  try {
    const code = `
      export async function admit(value: number) {
        await new Promise(resolve => setTimeout(resolve, 20));
        return value !== 0;
      }
      export async function holds() { return true; }
    `;
    await writeFile(path.join(directory, 'properties.ts'), code);
    const base = request(directory);
    const inputExportRequest = { ...base.inputExportRequest,
      sources: [{ module: 'properties.ts', sha256: createHash('sha256').update(code).digest('hex') }] };
    const manifest = { ...base.manifest,
      predicate: { ...base.manifest.predicate, exportName: 'holds' },
      precondition: { ...base.manifest.predicate, exportName: 'admit' } };
    const inputs = { ...base, manifest, inputExportRequest, timeoutMillis: 5000, numRuns: 2,
      examples: [[encodeJsValue(1)], [encodeJsValue(0)], [encodeJsValue(1)]] };

    const ordinary = (await executeProperty(inputs)).result;
    const timed = (await executeProperty({ ...inputs,
      inputExportRequest: { ...inputExportRequest, recordInputTiming: true } })).result;

    const records = timed.inputExport!.records;
    assert.deepEqual(records.map(({ admittedAtMillis, ...record }) => record), ordinary.inputExport!.records);
    assert.deepEqual(records.map(r => r.admission), ['admitted', 'rejected', 'admitted']);
    assert.equal(records[1]!.admittedAtMillis, undefined);
    const first = records[0]!.admittedAtMillis!;
    const last = records[2]!.admittedAtMillis!;
    assert.ok(first >= 10 && last >= first + 20 && last <= timed.executionTimeMillis);
  } finally {
    await rm(directory, { recursive: true, force: true });
  }
});

test('timing stays within the byte cap even when synchronous inputs must be dropped', async () => {
  const directory = await realpath(await mkdtemp(path.join(tmpdir(), 'usvm-input-export-')));
  try {
    const code = 'export function holds(value: number) { return true; }';
    await writeFile(path.join(directory, 'properties.ts'), code);
    const base = request(directory);
    const manifest = { ...base.manifest, predicate: { module: 'properties.ts', exportName: 'holds', executionKind: 'sync' } };
    const inputExportRequest = { ...base.inputExportRequest, maxBytes: 1024, recordInputTiming: true,
      sources: [{ module: 'properties.ts', sha256: createHash('sha256').update(code).digest('hex') }] };

    const { result } = await executeProperty({ ...base, manifest, inputExportRequest, numRuns: 100, timeoutMillis: 5000 });

    const receipt = result.inputExport!;
    assert.ok(receipt.records.length > 0 && receipt.droppedInvocations > 0);
    assert.equal(receipt.records.length + receipt.droppedInvocations, 100);
    assert.ok(receipt.records.every(r => Number.isInteger(r.admittedAtMillis)));
    assert.ok(Buffer.byteLength(JSON.stringify(receipt)) <= inputExportRequest.maxBytes);
  } finally {
    await rm(directory, { recursive: true, force: true });
  }
});

test('explicit large input export remains bounded without changing the ordinary byte allowance', () => {
  const ordinary = request('/unused');
  const large = { ...ordinary.inputExportRequest, maxBytes: 64 * 1024 * 1024 };

  assert.equal(validateInputExportRequest(large, ordinary.manifest).maxBytes, 64 * 1024 * 1024);
  assert.equal(validateInputExportRequest(ordinary.inputExportRequest, ordinary.manifest).maxBytes, 65_536);
});
