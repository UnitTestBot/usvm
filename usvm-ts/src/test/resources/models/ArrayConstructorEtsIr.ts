// @ts-nocheck
// noinspection JSUnusedGlobalSymbols

class ColumnTracker {
    tracker!: number[];

    update(columns: number): number {
        this.tracker = new Array(columns);
        const alias = this.tracker.fill(0, 0, this.tracker.length);

        return alias === this.tracker && alias.length === columns
            && this.tracker[0] === 0 && this.tracker[1] === 0
            && this.tracker[2] === 0 && this.tracker[3] === 0 ? 1 : 0;
    }
}

export class ArrayConstructorEtsIr {
    callableArrayCreatesHolesAndAcceptsWrites(): number {
        const values = Array(3);
        const startsWithUndefined = values[0] === undefined;
        values[0] = 4;
        values[1] = 5;
        values[2] = 6;

        return (startsWithUndefined ? 1 : 0) * 10000
            + values.length * 1000
            + values[0] * 100
            + values[1] * 10
            + values[2];
    }

    callableArraySupportsNestedAssignment(): number {
        const result: number[][] = Array(2);
        result[0] = [4, 5];
        result[1] = [6];

        return result.length * 100 + result[0][1] * 10 + result[1][0];
    }

    negativeLength(): any[] {
        return Array(-1);
    }

    fractionalLength(): any[] {
        return Array(1.5);
    }

    nanLength(): any[] {
        return Array(NaN);
    }

    infiniteLength(): any[] {
        return Array(Infinity);
    }

    oversizedLength(): any[] {
        return Array(17);
    }

    fullFillInitializesSparseNumberArray(): number {
        const values = new Array(3).fill(7);
        return values.length * 1000 + values[0] * 100 + values[1] * 10 + values[2];
    }

    fullFillInitializesSparseBooleanArray(): number {
        const values = new Array<boolean>(3).fill(true);
        return values.length * 1000
            + (values[0] ? 1 : 0) * 100
            + (values[1] ? 1 : 0) * 10
            + (values[2] ? 1 : 0);
    }

    fillTracker(): number {
        return new ColumnTracker().update(4);
    }

    fillWithCurrentLength(): number {
        const values = new Array<number>(3);
        values.fill(7, 0, values.length);

        return values[0] * 100 + values[1] * 10 + values[2];
    }

    fillWithOmittedEnd(): number {
        const values = new Array<number>(2);
        values.fill(7, -0);

        return values[0] * 10 + values[1];
    }

    fillWithDefaultBounds(): number {
        const values = new Array<number>(2);
        values.fill(7, undefined, undefined);

        return values[0] * 10 + values[1];
    }

    fillAtCapacity(): number {
        const values = new Array<number>(16);
        values.fill(7, 0, values.length);

        return values[0] * 10 + values[15];
    }

    fillFromOne(): number {
        const values = new Array<number>(3);
        return values.fill(7, 1, values.length).length;
    }

    fillWithShorterLength(): number {
        const values = new Array<number>(3);
        const shorter = new Array<number>(2);

        return values.fill(7, 0, shorter.length).length;
    }

    fillAboveCapacity(): number {
        const values = new Array<number>(17);
        return values.fill(7, 0, values.length).length;
    }

    shadowedFill(): number {
        const values = new Array<number>(3);
        values.fill = undefined;

        return values.fill(7, 0, values.length).length;
    }

    shadowedArrayIsNotModeled(): number {
        const Array = (arrayLength?: number): any[] => [arrayLength];
        return Array(2)[0];
    }
}
