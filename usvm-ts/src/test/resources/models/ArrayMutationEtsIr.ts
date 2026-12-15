// @ts-nocheck
// noinspection JSUnusedGlobalSymbols

export class ArrayMutationEtsIr {
    pushBoxed(flag: boolean): number {
        const values = [1];
        const value: any = flag ? 7 : undefined;
        const alias: any[] = values;
        const length = alias.push(value);
        if (length !== 2 || alias[0] !== 1) return -1;
        return flag ? (alias[1] === 7 ? 1 : -1) : (alias[1] === undefined ? 2 : -1);
    }

    fillBoxed(values: number[], flag: boolean): number {
        const value: any = flag ? 7 : undefined;
        const alias: any[] = values;
        alias.fill(value);
        return flag ? (alias[0] === 7 ? 1 : -1) : (alias[0] === undefined ? 2 : -1);
    }

    unshiftBoxed(values: number[], flag: boolean): number {
        const value: any = flag ? 7 : undefined;
        const alias: any[] = values;
        const length = alias.unshift(value);
        if (length !== 3 || alias[1] !== 1 || alias[2] !== 2) return -1;
        return flag ? (alias[0] === 7 ? 1 : -1) : (alias[0] === undefined ? 2 : -1);
    }

    pushSupportedArities(): number {
        const values: number[] = [];
        const zero = values.push();
        const one = values.push(4);
        const three = values.push(5, 6, 7);
        return zero * 10000 + one * 1000 + three * 100 + values[0] * 10 + values[3];
    }

    pushTooManyArguments(): number {
        const values: number[] = [];
        return values.push(1, 2, 3, 4);
    }

    fillNegativeFractionAndInfinity(values: number[]): number {
        values.fill(9, -2.8, Infinity);
        return values[0] * 1000 + values[1] * 100 + values[2] * 10 + values[3];
    }

    fillNaNAndFraction(values: number[]): number {
        values.fill(7, NaN, 1.9);
        return values[0] * 1000 + values[1] * 100 + values[2] * 10 + values[3];
    }

    reverseDense(values: number[]): number {
        const result = values.reverse();
        return result[0] * 1000 + result[1] * 100 + result[2] * 10 + result[3];
    }

    unshiftDense(values: number[]): number {
        const length = values.unshift(7, 8);
        return length * 10000 + values[0] * 1000 + values[1] * 100 + values[2] * 10 + values[3];
    }

    sliceDense(values: number[]): number {
        const result = values.slice(-3.8, Infinity);
        return result.length * 10000
            + result[0] * 1000
            + result[1] * 100
            + result[2] * 10
            + values.length;
    }

    sliceIgnoresExtraString(values: number[]): number {
        const result = values.slice(0, 2, "ignored");
        return result[0] * 10 + result[1];
    }

    sliceEvaluatesIgnoredArgument(values: number[]): number {
        let extraEffect = 0;
        const result = values.slice(0, 2, extraEffect = 7);
        return result[0] * 1000 + result[1] * 100 + values[2] * 10 + extraEffect;
    }

    fillIgnoresExtraString(values: number[]): number {
        values.fill(9, 0, 2, "ignored");
        return values[0] * 100 + values[1] * 10 + values[2];
    }

    reverseIgnoresExtraString(values: number[]): number {
        values.reverse("ignored");
        return values[0] * 100 + values[1] * 10 + values[2];
    }

    concatDense(values: number[], other: number[]): number {
        const result = values.concat(other);
        return result.length * 10000
            + result[0] * 1000
            + result[1] * 100
            + result[2] * 10
            + result[3];
    }

    concatLocal(): number {
        const first = [1];
        const second = [2];
        const partial = first.concat(second);
        const result = partial.concat([3]);

        first[0] = 7;
        second[0] = 8;
        partial[0] = 9;
        if (result.length !== 3 || partial.length !== 2 || partial[1] !== 2) return -1;
        return result[0] * 100 + result[1] * 10 + result[2];
    }

    concatFromMap(): number {
        const map = new Map<number, number[]>();
        map.set(2, [3]);
        map.set(1, [4]);

        let result: any[] = [];
        for (const part of map.values()) {
            result = result.concat(part);
        }

        if (result.length !== 2 || result[0] !== 3 || result[1] !== 4) return -1;
        return 34;
    }

    concatEmptyFirst(): number {
        const map = new Map<number, number[]>();
        map.set(1, []);
        map.set(2, [7]);

        let result: any[] = [];
        for (const part of map.values()) result = result.concat(part);

        return result.length === 1 && result[0] === 7 ? 7 : -1;
    }

    concatEmptyLast(): number {
        const map = new Map<number, number[]>();
        map.set(1, [7]);
        map.set(2, []);

        let result: any[] = [];
        for (const part of map.values()) result = result.concat(part);

        return result.length === 1 && result[0] === 7 ? 7 : -1;
    }

    concatNonemptyUntypedSource(): number {
        const other: any[] = [];
        other[0] = 2;

        return [1].concat(other).length;
    }

    concatEmptyArrayLike(): number {
        const other: any = { length: 0 };

        return [1].concat(other).length;
    }

    concatAtCapacity(): number {
        const values = [1, 2, 3, 4, 5, 6, 7, 8];
        const result = values.concat(values);

        if (result[7] !== 8 || result[8] !== 1 || result[15] !== 8) return -1;
        return result.length;
    }

    concatSparseReceiver(): number {
        const values = [1, 2];
        delete values[0];

        return values.concat([3]).length;
    }

    concatSparseArgument(): number {
        const other = [2, 3];
        delete other[1];

        return [1].concat(other).length;
    }

    concatExtraArgument(): number {
        return [1].concat([2], [3]).length;
    }

    concatAboveCapacity(): number {
        const left = [1, 2, 3, 4, 5, 6, 7, 8];
        const right = [1, 2, 3, 4, 5, 6, 7, 8, 9];

        return left.concat(right).length;
    }

    concatBoxedScalar(): number {
        const map = new Map<number, number>();
        map.set(1, 2);

        const value = map.values().next().value;
        return [1].concat(value).length;
    }

    sliceThenDelete(values: number[]): number {
        const copy = values.slice(1, 3);
        if (copy.length !== 2 || copy[0] !== 2 || copy[1] !== 3) return -1;

        delete copy[0];

        if (copy.length !== 2 || copy[0] !== undefined) return -2;
        return values[1] * 10 + copy[1];
    }

    unprovenReverseUsesResidual(values: number[]): number[] {
        return values.reverse();
    }
}
