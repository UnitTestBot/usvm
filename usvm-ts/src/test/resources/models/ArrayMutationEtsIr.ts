// @ts-nocheck
// noinspection JSUnusedGlobalSymbols

interface SortRecord {
    key: string;
    id: number;
}

class SortAccessor {
    reads: number = 0;

    get key(): string {
        this.reads++;
        return "a";
    }
}

export class ArrayMutationEtsIr {
    sortWithGetter(): number {
        const first = new SortAccessor();
        const values = [first, new SortAccessor()];

        values.sort((left, right) => {
            if (left.key < right.key) return -1;
            if (left.key > right.key) return 1;
            return 0;
        });

        return first.reads;
    }

    sortDeletedField(): SortRecord[] {
        const values = [{ key: "b", id: 1 }, { key: "a", id: 2 }];
        delete values[0].key;

        return values.sort((left, right) => {
            if (left.key < right.key) return -1;
            if (left.key > right.key) return 1;
            return 0;
        });
    }

    sortInconsistentRecord(): SortRecord[] {
        const values = [{ key: "b", id: 1 }, { key: "a", id: 2 }];

        return values.sort((left, right) => {
            if (left.key < right.key) return -1;
            if (left.key > right.key) return -1;
            return 0;
        });
    }

    sortWithThis(): number[] {
        return [3, 2, 1].sort(function(left, right) {
            return left - this.key;
        });
    }

    sortWithLoop(): number[] {
        return [1, 2, 3].sort((left, right) => {
            while (left > right) left = left - 1;
            return left - right;
        });
    }

    sortInconsistent(): number[] {
        return [3, 2, 1].sort((left, right) => {
            if (left < right) return right - left;
            return left - right;
        });
    }

    sortConditionalThrow(): number[] {
        return [4, 2, 1, 5, 3].sort((left, right) => {
            if (left > 4) throw 7;
            return left - right;
        });
    }

    sortCoercion(): number[] {
        return [1, "4", 3].sort((left, right) => left - right);
    }

    sortTenRecords(): number {
        const records: SortRecord[] = [
            { key: "a", id: 1 }, { key: "b", id: 2 }, { key: "c", id: 3 }, { key: "d", id: 4 },
            { key: "e", id: 5 }, { key: "f", id: 6 }, { key: "g", id: 7 }, { key: "h", id: 8 },
            { key: "i", id: 9 }, { key: "j", id: 10 },
        ];

        const sorted = records.sort((a: SortRecord, b: SortRecord) => {
            if (a.key < b.key) return -1;
            if (a.key > b.key) return 1;
            return 0;
        });

        return sorted === records && sorted[3].id === 4 && records[9].id === 10 ? 1 : 0;
    }

    sortAtCapacity(): number {
        const values = [16, 15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1];

        values.sort((left, right) => left - right);

        return values[0] === 1 && values[7] === 8 && values[15] === 16 ? 1 : 0;
    }

    sortWithCall(): number[] {
        return [3, 4].sort((left, right) => Math.floor(left - right));
    }

    sortFieldWrite(): number {
        const records = [{ key: 0 }, { key: 1 }];

        records.sort((left, right) => {
            left.key = 3;
            return left.key - right.key;
        });

        return records[0].key;
    }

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

    sortOwnSlots(): any[] {
        const values: any[] = [undefined, 1, 3, 4];
        delete values[1];

        return values.sort((left, right) => right - left);
    }

    sortOversize(): number[] {
        const values = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17];

        return values.sort((left, right) => left - right);
    }

    sortMutating(): number[] {
        const values = [3, 1, 2];

        return values.sort((left, right) => {
            values[0] = 7;
            return left - right;
        });
    }

    sortUnproven(values: number[]): number[] {
        return values.sort((left, right) => left - right);
    }

    sortImplicit(): number[] {
        return [10, 2].sort();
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
