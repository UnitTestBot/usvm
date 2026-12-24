import { AsyncLocalStorage } from 'node:async_hooks';
import { randomUUID } from 'node:crypto';
import { performance } from 'node:perf_hooks';
import { types } from 'node:util';
import { adapterDiagnostic } from './diagnostics.js';
import { encodeJsValue, protocolError, type TaggedJsValue } from './js-value.js';
import { stringifyProtocolJson } from './protocol-json.js';

export interface ObservationPointRequest {
  id: string;
  assertionId: string;
  operandId: string;
  source: SourcePoint;
  callSite: SourcePoint;
  kind: 'argument' | 'return' | 'intermediate' | 'pre' | 'post';
  inputIndex?: number;
}

export interface SourcePoint {
  module: string;
  line: number;
  column: number;
}

export interface ObservationSource {
  module: string;
  sha256: string;
}

export interface ObservationRequest {
  points: ObservationPointRequest[];
  sources: ObservationSource[];
  preferCoverage?: boolean;
  maxInvocations: number;
  maxPointsPerInvocation: number;
  maxArrayElements: number;
  maxBytes: number;
}

export interface ObservationValue {
  status: 'captured' | 'unsupported' | 'truncated';
  value?: TaggedJsValue;
  reason?: string;
}

interface InvocationRecord {
  invocationId: number;
  parentInvocationId: null;
  callSite: SourcePoint | null;
  origin: 'fast-check';
  phase: 'generation' | 'explicit' | 'shrink' | 'replay' | 'unknown';
  input: ObservationValue;
  admission: 'pending' | 'admitted' | 'rejected' | 'threw';
  outcome: 'pending' | 'holds' | 'false' | 'threw' | 'skipped';
  points: Array<Omit<ObservationPointRequest, 'id'> & {
    pointId: string;
    occurrence: number;
    eventOrdinal: number;
    value: ObservationValue;
  }>;
}

export interface ObservationArtifact {
  propertyId: string;
  runId: string;
  verifiedSources: ObservationSource[];
  buildStatus: 'unverified';
  invocations: InvocationRecord[];
  droppedInvocations: number;
  droppedPoints: number;
  captureTimeMillis: number;
}

interface ObservationContext {
  recorder: ObservationRecorder;
  invocation: InvocationRecord;
}

const contexts = new AsyncLocalStorage<ObservationContext>();
const hookSymbol = Symbol.for('org.usvm.ts.pbt.observe');

/** Explicit hook observes a computed value and returns the identical value. */
export function installObservationHook(): void {
  Object.defineProperty(globalThis, hookSymbol, {
    configurable: true,
    value: (pointId: string, value: unknown): unknown => {
      const context = contexts.getStore();
      context?.recorder.point(context.invocation, pointId, value);

      return value;
    },
  });
}

export class ObservationRecorder {
  private readonly artifact: ObservationArtifact;
  private readonly pointsById: Map<string, ObservationPointRequest>;
  private readonly selection?: CoverageSelection;

  constructor(propertyId: string, private readonly request: ObservationRequest) {
    this.pointsById = new Map(request.points.map((point) => [point.id, point]));
    this.artifact = {
      propertyId,
      runId: randomUUID(),
      verifiedSources: request.sources,
      buildStatus: 'unverified',
      invocations: [],
      droppedInvocations: 0,
      droppedPoints: 0,
      captureTimeMillis: 0,
    };

    const reserved = this.reservedArtifactBytes();
    if (reserved > request.maxBytes) {
      throw protocolError(
        adapterDiagnostic.protocolRequestInvalid,
        'Observation identity and source metadata exceed the artifact byte budget',
        'observationRequest.maxBytes',
      );
    }
    if (request.preferCoverage) {
      this.selection = new CoverageSelection(this.artifact, request.maxInvocations, request.maxBytes - reserved);
    }
  }

  get result(): ObservationArtifact {
    this.artifact.captureTimeMillis = Math.round(this.artifact.captureTimeMillis);

    return this.artifact;
  }

  run<T>(
    values: unknown[],
    phase: InvocationRecord['phase'],
    invocation: () => T,
  ): T {
    if (!this.selection && this.artifact.invocations.length >= this.request.maxInvocations) {
      this.artifact.droppedInvocations = incrementCounter(this.artifact.droppedInvocations);

      return invocation();
    }

    const record: InvocationRecord = {
      invocationId: this.selection?.begin() ?? this.artifact.invocations.length,
      parentInvocationId: null,
      callSite: this.request.points[0]?.callSite ?? null,
      origin: 'fast-check',
      phase,
      input: this.snapshot(values),
      admission: 'pending',
      outcome: 'pending',
      points: [],
    };
    if (this.selection) {
      return contexts.run({ recorder: this, invocation: record }, invocation);
    }

    this.artifact.invocations.push(record);
    if (this.reservedArtifactBytes() > this.request.maxBytes) {
      this.artifact.invocations.pop();
      this.artifact.droppedInvocations = incrementCounter(this.artifact.droppedInvocations);

      return invocation();
    }

    return contexts.run({ recorder: this, invocation: record }, invocation);
  }

  finish(admission: InvocationRecord['admission'], outcome: InvocationRecord['outcome']): void {
    const record = contexts.getStore()?.invocation;
    if (record !== undefined) {
      record.admission = admission;
      record.outcome = outcome;
    }
  }

  /** Request the profile only after the callback admitted and passed this exact input. */
  get eligibleForCoverage(): boolean {
    if (!this.selection) return false;

    const context = contexts.getStore();
    if (context?.recorder !== this) return false;

    const { phase, admission, outcome, input } = context.invocation;
    return (phase === 'generation' || phase === 'explicit') && admission === 'admitted' && outcome === 'holds'
      && input.status === 'captured' && input.value?.kind === 'array'
      && input.value.elements.every(value => value.kind === 'number' || value.kind === 'boolean');
  }

  retain(novelty: number): void {
    const context = contexts.getStore();
    if (context?.recorder === this && this.eligibleForCoverage) {
      this.selection?.offer(context.invocation, novelty);
    }
  }

  point(record: InvocationRecord, pointId: string, value: unknown): void {
    const point = this.pointsById.get(pointId);
    if (point === undefined || record.points.length >= this.request.maxPointsPerInvocation) {
      this.artifact.droppedPoints = incrementCounter(this.artifact.droppedPoints);

      return;
    }

    record.points.push({
      pointId: point.id,
      assertionId: point.assertionId,
      operandId: point.operandId,
      source: point.source,
      callSite: point.callSite,
      kind: point.kind,
      ...(point.inputIndex === undefined ? {} : { inputIndex: point.inputIndex }),
      occurrence: record.points.filter((event) => event.pointId === point.id).length,
      eventOrdinal: record.points.length,
      value: this.snapshot(value),
    });
    if (this.reservedArtifactBytes() > this.request.maxBytes) {
      record.points.pop();
      this.artifact.droppedPoints = incrementCounter(this.artifact.droppedPoints);
    }
  }

  private snapshot(value: unknown): ObservationValue {
    const startedAt = performance.now();
    try {
      const budget = { remaining: this.selection?.capacity ?? this.request.maxBytes - this.reservedArtifactBytes() };

      return captureValue(value, this.request.maxArrayElements, new WeakSet(), 0, budget);
    } finally {
      this.artifact.captureTimeMillis = Math.min(
        Number.MAX_SAFE_INTEGER,
        this.artifact.captureTimeMillis + performance.now() - startedAt,
      );
    }
  }

  private reservedArtifactBytes(): number {
    // Reserve final counters/timing and the longest admission/outcome before accepting any record.
    // Completing an async invocation or incrementing dropped counters must never grow past maxBytes.
    const envelope = {
      ...this.artifact,
      invocations: this.artifact.invocations.map((record) => ({
        ...record,
        admission: 'rejected',
        outcome: 'pending',
      })),
      droppedInvocations: Number.MAX_SAFE_INTEGER,
      droppedPoints: Number.MAX_SAFE_INTEGER,
      captureTimeMillis: Number.MAX_SAFE_INTEGER,
    };

    return Buffer.byteLength(stringifyProtocolJson(envelope), 'utf8');
  }
}

/** Preserve chronological IDs even when a later profile displaces an earlier sample. */
class CoverageSelection {
  private readonly retained: { record: InvocationRecord; rank: number; bytes: number }[] = [];
  private invocationCount = 0;
  private used = 0;

  constructor(
    private readonly artifact: ObservationArtifact,
    private readonly limit: number,
    readonly capacity: number,
  ) {}

  begin(): number {
    // Count every attempt, including rejections which never reach coverage.admit().
    this.artifact.droppedInvocations = incrementCounter(this.artifact.droppedInvocations);
    return this.invocationCount++;
  }

  offer(record: InvocationRecord, rank: number): void {
    // Reserve a comma per entry. The enclosing artifact already reserves all counters.
    const bytes = Buffer.byteLength(stringifyProtocolJson(record), 'utf8') + 1;
    if (bytes > this.capacity) return;

    let keep = this.retained.length;
    let cost = this.used + bytes;
    while (keep >= this.limit || cost > this.capacity) {
      const victim = this.retained[keep - 1];
      if (!victim || victim.rank >= rank) return;
      cost -= victim.bytes;
      keep--;
    }

    // Commit only after the complete candidate fits. Earlier records win ties.
    const removed = this.retained.length - keep;
    this.retained.length = keep;
    this.retained.push({ record, rank, bytes });
    this.retained.sort((a, b) => b.rank - a.rank || a.record.invocationId - b.record.invocationId);
    this.used = cost;
    this.artifact.droppedInvocations += removed - 1;
    this.artifact.invocations = this.retained.map(entry => entry.record)
      .sort((a, b) => a.invocationId - b.invocationId);
  }
}

function incrementCounter(value: number): number {
  return Math.min(Number.MAX_SAFE_INTEGER, value + 1);
}

interface CaptureBudget {
  remaining: number;
}

type CaptureResult =
  | { status: 'captured'; value: TaggedJsValue }
  | { status: 'unsupported' | 'truncated'; reason: string };

const stringCodeUnit = Function.prototype.call.bind(String.prototype.charCodeAt) as
  (value: string, index: number) => number;

function captureValue(
  value: unknown,
  maxArrayElements: number,
  seen: WeakSet<object>,
  depth: number,
  budget: CaptureBudget,
): CaptureResult {
  if (budget.remaining < 0) return { status: 'truncated', reason: 'byte-budget' };

  if (typeof value === 'string') {
    budget.remaining -= '{"kind":"string","value":}'.length;
    if (!reserveJsonString(value, budget)) return { status: 'truncated', reason: 'byte-budget' };

    return { status: 'captured', value: { kind: 'string', value } };
  }
  if (value === null || value === undefined || typeof value === 'boolean' || typeof value === 'number') {
    const tagged = encodeJsValue(value);
    budget.remaining -= stringifyProtocolJson(tagged).length;
    if (budget.remaining < 0) return { status: 'truncated', reason: 'byte-budget' };

    return { status: 'captured', value: tagged };
  }

  if (types.isProxy(value)) return { status: 'unsupported', reason: 'proxy' };
  if (typeof value !== 'object' || value === null) return { status: 'unsupported', reason: 'unsupported-type' };
  if (!Array.isArray(value)) return captureObject(value, maxArrayElements, seen, depth, budget);
  if (depth >= 4) return { status: 'unsupported', reason: 'depth-limit' };
  if (Object.getPrototypeOf(value) !== Array.prototype) return { status: 'unsupported', reason: 'array-prototype' };
  if (seen.has(value)) return { status: 'unsupported', reason: 'alias-or-cycle' };
  if (value.length > maxArrayElements) return { status: 'unsupported', reason: 'array-element-limit' };

  budget.remaining -= '{"kind":"array","elements":[]}'.length;
  if (budget.remaining < 0) return { status: 'truncated', reason: 'byte-budget' };

  seen.add(value);
  const elements: TaggedJsValue[] = [];
  for (let index = 0; index < value.length; index += 1) {
    if (index > 0) budget.remaining -= 1;
    if (budget.remaining < 0) return { status: 'truncated', reason: 'byte-budget' };

    const descriptor = Object.getOwnPropertyDescriptor(value, String(index));
    if (descriptor === undefined) return { status: 'unsupported', reason: 'sparse-array' };
    if (!('value' in descriptor)) return { status: 'unsupported', reason: 'accessor' };

    const captured = captureValue(descriptor.value, maxArrayElements, seen, depth + 1, budget);
    if (captured.status !== 'captured') return captured;

    elements.push(captured.value);
  }

  // Inspect names only after the bounded value walk, rather than allocating every descriptor up front.
  const hasExtraProperty = Object.getOwnPropertyNames(value)
    .some((key) => key !== 'length' && !/^(0|[1-9]\d*)$/.test(key));
  if (hasExtraProperty || Object.getOwnPropertySymbols(value).length > 0) {
    return { status: 'unsupported', reason: 'array-extra-property' };
  }

  return { status: 'captured', value: { kind: 'array', elements } };
}

function captureObject(
  value: object,
  maxArrayElements: number,
  seen: WeakSet<object>,
  depth: number,
  budget: CaptureBudget,
): CaptureResult {
  if (depth >= 4) return { status: 'unsupported', reason: 'depth-limit' };
  if (Object.getPrototypeOf(value) !== Object.prototype) return { status: 'unsupported', reason: 'object-prototype' };
  if (seen.has(value)) return { status: 'unsupported', reason: 'alias-or-cycle' };

  budget.remaining -= '{"kind":"object","fields":{}}'.length;
  if (budget.remaining < 0) return { status: 'truncated', reason: 'byte-budget' };

  seen.add(value);
  const entries: Array<readonly [string, TaggedJsValue]> = [];
  for (const name in value) {
    const descriptor = Object.getOwnPropertyDescriptor(value, name);
    if (descriptor === undefined) continue;
    if (entries.length >= 32) return { status: 'unsupported', reason: 'object-field-limit' };
    if (['__proto__', 'constructor', 'prototype'].includes(name)) {
      return { status: 'unsupported', reason: 'object-property-name' };
    }
    if (!('value' in descriptor)) return { status: 'unsupported', reason: 'accessor' };

    budget.remaining -= entries.length === 0 ? 1 : 2; // Colon and, after the first field, comma.
    if (!reserveJsonString(name, budget)) return { status: 'truncated', reason: 'byte-budget' };
    const captured = captureValue(descriptor.value, maxArrayElements, seen, depth + 1, budget);
    if (captured.status !== 'captured') return captured;

    entries.push([name, captured.value]);
  }

  // Reject properties the wire format cannot preserve, after the bounded value walk.
  const hasHiddenProperties = Object.getOwnPropertyNames(value).length !== entries.length
    || Object.getOwnPropertySymbols(value).length > 0;
  if (hasHiddenProperties) return { status: 'unsupported', reason: 'object-hidden-property' };

  return { status: 'captured', value: { kind: 'object', fields: Object.fromEntries(entries) } };
}

function reserveJsonString(value: string, budget: CaptureBudget): boolean {
  // Count the actual JSON UTF-8 cost without allocating its escaped representation.
  // Stop at the first excess: a large string or nested array never requires a full serialization.
  budget.remaining -= 2;
  for (let index = 0; index < value.length && budget.remaining >= 0; index += 1) {
    const unit = stringCodeUnit(value, index);
    if (unit === 0x22 || unit === 0x5c || unit === 0x08 || unit === 0x09
      || unit === 0x0a || unit === 0x0c || unit === 0x0d) {
      budget.remaining -= 2;
    } else if (unit < 0x20) {
      budget.remaining -= 6;
    } else if (unit < 0x80) {
      budget.remaining -= 1;
    } else if (unit < 0x800) {
      budget.remaining -= 2;
    } else if (unit >= 0xd800 && unit <= 0xdbff) {
      const next = stringCodeUnit(value, index + 1);
      const isSurrogatePair = next >= 0xdc00 && next <= 0xdfff;
      budget.remaining -= isSurrogatePair ? 4 : 6;
      if (isSurrogatePair) index += 1;
    } else {
      budget.remaining -= unit >= 0xdc00 && unit <= 0xdfff ? 6 : 3;
    }
  }

  return budget.remaining >= 0;
}
