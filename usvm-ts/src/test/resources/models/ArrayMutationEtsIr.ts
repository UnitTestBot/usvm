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

    sliceOwnSlots(): any[] {
        const values: any[] = [9, 4, 5, undefined, 6];
        delete values[2];

        return values.slice(1, 5).slice(-4);
    }

    sliceHeapStorage(): number {
        const values = new Array<number>(3);
        values[0] = 7;
        values[1] = 4;
        values[2] = 1;

        const empty = values.slice(2, 1);
        const copy = values.slice(0, 1);
        copy[0] = 9;

        return empty.length * 100 + values[0] * 10 + copy[0];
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

    concatOwnSlots(): any[] {
        const left: any[] = [7, undefined];
        const other: any[] = [9, undefined];
        delete left[1];
        delete other[0];

        return left.concat(other, left);
    }

    concatTooManyArguments(): number[] {
        return [1].concat([2], [3], [4]);
    }

    concatScalar(): number[] {
        return [1].concat([2], 3);
    }

    concatUnknownArgument(other: number[]): number[] {
        return [1].concat([2], other);
    }

    concatIncompatibleStorage(): any[] {
        return [1].concat([true]);
    }

    concatExplicitUndefined(): any[] {
        return [1].concat([2], undefined);
    }

    concatAtCapacity(): number {
        const values = [1, 2, 3, 4, 5, 6, 7, 8];

        const result = values.concat(values);

        return result.length === 16 && result[7] === 8 && result[8] === 1 && result[15] === 8 ? 1 : 0;
    }

    concatOversize(): number[] {
        const values = [1, 2, 3, 4, 5, 6, 7, 8];

        return values.concat(values, [9]);
    }

    concatDense(values: number[], other: number[]): number {
        const result = values.concat(other);
        return result.length * 10000
            + result[0] * 1000
            + result[1] * 100
            + result[2] * 10
            + result[3];
    }

    unprovenReverseUsesResidual(values: number[]): number[] {
        return values.reverse();
    }
}
