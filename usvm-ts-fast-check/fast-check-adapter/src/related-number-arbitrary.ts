import fc from 'fast-check';
import type { PropertyManifestInput } from './execute-property.js';
import { decodeJsNumber, type JsConcreteValue } from './js-value.js';

interface NumericRange {
  min: number;
  max: number;
  integer: boolean;
}

interface NumericSlot extends NumericRange {
  index: number;
}

const smallOffsets = [-1, 1, -2, 2];
const commonAnchors = [0, 1, -1, 2, -2, 4, 8, 16];
// Keep the original pair-selection stream for small signatures.
const maxEagerNumericSlots = 16;
const maxSourceAnchors = 256;

/** Adds sampling bias without changing the underlying input support. */
export function relatedNumberArbitrary(
  inputs: PropertyManifestInput[],
  independentSlots: fc.Arbitrary<JsConcreteValue>[],
  sourceLiterals?: readonly number[],
): fc.Arbitrary<JsConcreteValue[]> {
  const numericSlots = inputs.flatMap((input, index): NumericSlot[] => {
    const range = numericRange(input.domain);
    return range === undefined ? [] : [{ ...range, index }];
  });
  const independent = fc.tuple(...independentSlots);
  if (numericSlots.length === 0) return independent;

  const enrichedSlots = [...independentSlots];
  for (const slot of numericSlots) {
    const anchors = anchorsIn(slot);
    if (anchors.length !== 0) {
      enrichedSlots[slot.index] = fc.oneof(independentSlots[slot.index]!, fc.constantFrom(...anchors));
    }
  }

  const enriched = fc.tuple(...enrichedSlots);
  const branches = [
    { weight: 2, arbitrary: independent },
    { weight: 2, arbitrary: enriched },
  ];

  const pairs = pairArbitrary(numericSlots, enriched);
  if (pairs !== undefined) {
    branches.push({ weight: 4, arbitrary: pairs });
  }

  if (numericSlots.length > 2) {
    const preferred = numericSlots.length <= maxEagerNumericSlots ? numericSlots.flatMap(anchorsIn) : [];
    const repeated = sharedValue(intersection(numericSlots), preferred);
    if (repeated !== undefined) {
      branches.push({
        weight: 2,
        arbitrary: fc.tuple(enriched, repeated).map(([values, anchor]) => {
          const repeatedValues = [...values];
          for (const { index } of numericSlots) repeatedValues[index] = anchor;
          return repeatedValues;
        }),
      });
    }
  }

  const related = fc.oneof(...branches);
  if (sourceLiterals === undefined) return related;

  const withOneChange = changeOneNumber(related, numericSlots, sourceLiterals, independentSlots);
  const shared = sourceAnchors(intersection(numericSlots), sourceLiterals);
  if (shared.length === 0) return fc.oneof(related, withOneChange);

  const repeated = repeatSourceNumber(shared, numericSlots, independentSlots);
  return fc.oneof({ weight: 2, arbitrary: related }, withOneChange, repeated);
}

function sourceAnchors(range: NumericRange, magnitudes: readonly number[]): number[] {
  const anchors: number[] = [];
  for (const magnitude of magnitudes) {
    for (const value of [magnitude, -magnitude]) {
      if (contains(range, value)) anchors.push(value);
      if (anchors.length === maxSourceAnchors) return anchors;
    }
  }
  return anchors;
}

function neighborIn(slot: NumericSlot, anchor: number, offset: number): number {
  if (offset === 0) return anchor;

  const neighbor = anchor + offset;
  const exact = Number.isFinite(neighbor) && neighbor - anchor === offset && neighbor - offset === anchor;
  return exact && contains(slot, neighbor) ? neighbor : anchor;
}

function changeOneNumber(
  related: fc.Arbitrary<JsConcreteValue[]>,
  numericSlots: NumericSlot[],
  literals: readonly number[],
  independentSlots: fc.Arbitrary<JsConcreteValue>[],
): fc.Arbitrary<JsConcreteValue[]> {
  const coordinates = numericSlots.map(slot => {
    const anchors = sourceAnchors(slot, literals);
    const anchor = anchors.length === 0 ? fc.constant(null) : fc.oneof(fc.constant(null), fc.constantFrom(...anchors));
    return anchor.map(value => ({ slot, value }));
  });
  const choice = fc.tuple(fc.oneof(...coordinates), fc.constantFrom(-1, 0, 1));

  return fc.tuple(related, fc.noShrink(choice)).chain(([values, [{ slot, value }, offset]]) => {
    const original = values[slot.index] as number;
    const initial = neighborIn(slot, value ?? original, offset);
    return new SourceNumber(initial, independentSlots[slot.index]!).map(replacement => {
      const changed = [...values];
      changed[slot.index] = replacement;
      return changed;
    });
  });
}

function repeatSourceNumber(
  anchors: number[],
  numericSlots: NumericSlot[],
  independentSlots: fc.Arbitrary<JsConcreteValue>[],
): fc.Arbitrary<JsConcreteValue[]> {
  const coordinate = fc.oneof(fc.constant(null), fc.integer({ min: 0, max: numericSlots.length - 1 }));
  const choice = fc.tuple(fc.constantFrom(...anchors), coordinate, fc.constantFrom(-1, 1));

  return fc.noShrink(choice).chain(([anchor, position, offset]) => {
    const slots = [...independentSlots];
    for (const [index, slot] of numericSlots.entries()) {
      const value = index === position ? neighborIn(slot, anchor, offset) : anchor;
      slots[slot.index] = new SourceNumber(value, independentSlots[slot.index]!);
    }

    return fc.tuple(...slots);
  });
}

/** Generate the chosen value once, then use the original scalar domain for all fast-check shrinks. */
class SourceNumber extends fc.Arbitrary<JsConcreteValue> {
  constructor(private readonly initial: number, private readonly domain: fc.Arbitrary<JsConcreteValue>) {
    super();
  }

  generate(): fc.Value<number> {
    return new fc.Value(this.initial, undefined);
  }

  canShrinkWithoutContext(value: unknown): value is JsConcreteValue {
    return this.domain.canShrinkWithoutContext(value);
  }

  shrink(value: JsConcreteValue, context: unknown): fc.Stream<fc.Value<JsConcreteValue>> {
    return this.domain.shrink(value, context);
  }
}

function pairArbitrary(
  slots: NumericSlot[],
  enriched: fc.Arbitrary<JsConcreteValue[]>,
): fc.Arbitrary<JsConcreteValue[]> | undefined {
  if (slots.length < 2) return undefined;

  if (slots.length <= maxEagerNumericSlots) {
    const pairs: fc.Arbitrary<JsConcreteValue[]>[] = [];
    for (const [position, left] of slots.entries()) {
      for (const right of slots.slice(position + 1)) {
        const related = relatedPair(left, right, enriched);
        if (related !== undefined) pairs.push(related);
      }
    }
    return pairs.length === 0 ? undefined : fc.oneof(...pairs);
  }

  const firstIndex = fc.integer({ min: 0, max: slots.length - 1 });
  const otherIndex = fc.integer({ min: 0, max: slots.length - 2 });
  return fc.tuple(firstIndex, otherIndex).chain(([first, other]) => {
    const second = other >= first ? other + 1 : other;
    const left = slots[Math.min(first, second)]!;
    const right = slots[Math.max(first, second)]!;
    return relatedPair(left, right, enriched) ?? enriched;
  });
}

function relatedPair(
  left: NumericSlot,
  right: NumericSlot,
  enriched: fc.Arbitrary<JsConcreteValue[]>,
): fc.Arbitrary<JsConcreteValue[]> | undefined {
  const pairs: fc.Arbitrary<[number, number]>[] = [];
  const anchors = [...anchorsIn(left), ...anchorsIn(right)];
  const equality = sharedValue(intersection([left, right]), anchors);
  if (equality !== undefined) {
    pairs.push(equality.map((value) => [value, value]));
  }

  for (const offset of smallOffsets) {
    // Safe integers keep the offset exact even when a number domain allows very large values.
    const offsetRange = {
      min: Math.max(left.min, Math.ceil(right.min) - offset, Number.MIN_SAFE_INTEGER, Number.MIN_SAFE_INTEGER - offset),
      max: Math.min(left.max, Math.floor(right.max) - offset, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER - offset),
      integer: true,
    };
    const shiftedAnchors = anchorsIn(left).concat(anchorsIn(right).map((value) => value - offset));
    const anchor = sharedValue(offsetRange, shiftedAnchors);
    if (anchor !== undefined) {
      pairs.push(anchor.map((value) => [value, value + offset]));
    }
  }

  if (pairs.length === 0) return undefined;

  return fc.tuple(enriched, fc.oneof(...pairs)).map(([values, [first, second]]) => {
    const relatedValues = [...values];
    relatedValues[left.index] = first;
    relatedValues[right.index] = second;
    return relatedValues;
  });
}

function sharedValue(range: NumericRange, preferred: number[]): fc.Arbitrary<number> | undefined {
  const min = range.integer ? Math.max(Math.ceil(range.min), Number.MIN_SAFE_INTEGER) : range.min;
  const max = range.integer ? Math.min(Math.floor(range.max), Number.MAX_SAFE_INTEGER) : range.max;
  if (min > max) return undefined;

  const normalized = { ...range, min: min || 0, max: max || 0 };
  const anchors = [...new Set([...anchorsIn(normalized), ...preferred.filter((value) => contains(normalized, value))])];
  const finiteMin = Math.max(normalized.min, -Number.MAX_VALUE);
  const finiteMax = Math.min(normalized.max, Number.MAX_VALUE);
  if (finiteMin > finiteMax) {
    return anchors.length === 0 ? undefined : fc.constantFrom(...anchors);
  }

  const arbitrary = range.integer
    ? fc.integer({ min: finiteMin, max: finiteMax })
    : fc.double({ min: finiteMin, max: finiteMax, noNaN: true, noDefaultInfinity: true });
  return anchors.length === 0 ? arbitrary : fc.oneof(arbitrary, fc.constantFrom(...anchors));
}

function anchorsIn(range: NumericRange): number[] {
  const { min, max } = range;
  const boundaryAnchors = [min, min + 1, max, max - 1];
  return [...new Set([...commonAnchors, ...boundaryAnchors].filter((value) => contains(range, value)))];
}

function contains(range: NumericRange, value: number): boolean {
  return value >= range.min && value <= range.max && (!range.integer || Number.isInteger(value) && !Object.is(value, -0));
}

function intersection(slots: NumericSlot[]): NumericRange {
  return slots.reduce<NumericRange>((shared, slot) => ({
    min: Math.max(shared.min, slot.min),
    max: Math.min(shared.max, slot.max),
    integer: shared.integer || slot.integer,
  }), { min: Number.NEGATIVE_INFINITY, max: Number.POSITIVE_INFINITY, integer: false });
}

function numericRange(domain: unknown): NumericRange | undefined {
  // projectDomain has already validated every input.
  const record = domain as Record<string, unknown>;
  if (record.kind === 'integer') {
    return { min: record.min as number, max: record.max as number, integer: true };
  }

  if (record.kind === 'number') {
    return { min: decodeJsNumber(record.min), max: decodeJsNumber(record.max), integer: false };
  }

  return undefined;
}
