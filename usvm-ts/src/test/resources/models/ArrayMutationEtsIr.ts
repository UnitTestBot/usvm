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

    pushPastSixteen(): number {
        const values: number[] = [];
        for (let i = 0; i < 16; i++) values.push(i);

        const length = values.push(16);
        if (values.length !== length) return -1;
        for (let i = 0; i < 17; i++) {
            if (values[i] !== i) return -1;
        }
        return length;
    }

    pushThreeToLimit(): number {
        const values: number[] = [];
        for (let i = 0; i < 61; i++) values.push(i);

        const length = values.push(61, 62, 63);
        if (values.length !== length) return -1;
        for (let i = 0; i < 64; i++) {
            if (values[i] !== i) return -1;
        }
        return length;
    }

    pushPastLimit(): number {
        const values = new Array<number>(64);
        return values.push(64);
    }

    pushThreePastLimit(): number {
        const values = new Array<number>(62);
        return values.push(62, 63, 64);
    }

    unshiftPastSixteen(): number {
        const values = new Array<number>(16);
        return values.unshift(1);
    }

    fillAfterLongPush(): number {
        const values = new Array<number>(16);
        values.push(1);
        return values.fill(2).length;
    }

    pushWithSymbolicLength(length: number): number {
        if (length !== 16) return 0;
        const values = new Array<number>(length);
        return values.push(1);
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

    unprovenReverseUsesResidual(values: number[]): number[] {
        return values.reverse();
    }
}
