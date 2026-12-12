export class SparseArrayIteratorSource {
    static unshiftSeveralHoles(): number {
        const values = [, 11];
        const length = values.unshift(7, 8, 9);
        const copy = [...values];
        return length === 5 && copy.length === 5 && copy[0] === 7 && copy[1] === 8 &&
            copy[2] === 9 && copy[3] === undefined && copy[4] === 11 ? 1 : 0;
    }

    static unshiftNoItems(): number {
        const values = [, 11];
        const length = values.unshift();
        const copy = [...values];
        return length === 2 && copy.length === 2 && copy[0] === undefined && copy[1] === 11 ? 1 : 0;
    }

    static reverseBoxedValues(): number {
        const values = [7, , 11];
        const alias: any[] = values;
        alias[0] = true;
        values.reverse();
        const copy = [...values];
        return copy.length === 3 && copy[0] === 11 && copy[1] === undefined && copy[2] === true ? 1 : 0;
    }

    static symbolicDeleteThenReverse(index: number): number {
        if (index !== 0 && index !== 1) return 0;
        const values = [7, 11];
        delete values[index];
        values.reverse();
        const copy = [...values];
        if (index === 0) return copy[0] === 11 && copy[1] === undefined ? 1 : 3;
        return copy[0] === undefined && copy[1] === 7 ? 2 : 3;
    }

    static reverseAsymmetricHoles(): number {
        const values = [, 7, 11];
        const alias = values.reverse();
        const copy = [...values];
        return alias === values && copy.length === 3 && copy[0] === 11 &&
            copy[1] === 7 && copy[2] === undefined ? 1 : 0;
    }

    static unshiftHoles(): number {
        const values = [, 11];
        const length = values.unshift(7);
        const copy = [...values];
        return length === 3 && copy.length === 3 && copy[0] === 7 &&
            copy[1] === undefined && copy[2] === 11 ? 1 : 0;
    }

    static literalHoles(): number {
        const values = [7, , 11];
        const copy = [...values];
        return values[1] === undefined && copy.length === 3 && copy[0] === 7 &&
            copy[1] === undefined && copy[2] === 11 ? 1 : 0;
    }

    static newArrayHoles(): number {
        const values = new Array<number>(3);
        values[1] = 7;
        const copy = [...values];
        return copy.length === 3 && copy[0] === undefined && copy[1] === 7 && copy[2] === undefined ? 1 : 0;
    }

    static deletedSlot(): number {
        const values = [7, 11];
        const removed = delete values[1];
        const copy = [...values];
        return removed && values[1] === undefined && copy.length === 2 && copy[0] === 7 && copy[1] === undefined ? 1 : 0;
    }

    static rewriteDeletedSlot(): number {
        const values = [7, 11];
        const alias: any[] = values;
        delete values[0];
        alias[0] = true;
        const copy = [...alias];
        return copy.length === 2 && copy[0] === true && copy[1] === 11 ? 1 : 0;
    }

    static movesPreserveHoles(): number {
        const values = [1, , 3];
        values.reverse();
        values.unshift(7);
        const removed = values.shift();
        const copy = [...values];
        return removed === 7 && copy.length === 3 && copy[0] === 3 && copy[1] === undefined && copy[2] === 1 ? 1 : 0;
    }

    static shiftMissingFirstSlot(): number {
        const values = [, 3];
        const removed = values.shift();
        const copy = [...values];
        return removed === undefined && copy.length === 1 && copy[0] === 3 ? 1 : 0;
    }

    static truncateAndMoveHoles(): number {
        const values = [7, , 11];
        values.length = 2;
        values.reverse();
        values.unshift(13);
        const last = values.pop();
        const copy = [...values];
        return last === 7 && copy.length === 2 && copy[0] === 13 && copy[1] === undefined ? 1 : 0;
    }

    static destructureHoles(): number {
        const [first = 7, second, ...rest] = [, 11, ,];
        return first === 7 && second === 11 && rest.length === 1 && rest[0] === undefined ? 1 : 0;
    }

    static forOfHoles(): number {
        let count = 0;
        for (const value of [, ,]) {
            if (value !== undefined) return 0;
            count++;
        }
        return count === 2 ? 1 : 0;
    }

    static liveDelete(): number {
        const values = [7, 11];
        let count = 0;
        let holes = 0;
        for (const value of values) {
            if (value === undefined) holes++;
            count++;
            delete values[1];
        }
        return count === 2 && holes === 1 ? 1 : 0;
    }

    static sourceObjectLookalike(): number {
        const Object = { setPrototypeOf: function (values: any[], prototype: any) { return values; } };
        const values = [, 7];

        Object.setPrototypeOf(values, { 0: 9 });
        const copy = [...values];

        return copy[0] === undefined && copy[1] === 7 ? 1 : 0;
    }

    static symbolicDelete(index: number): number {
        if (index !== 0 && index !== 1) return 0;
        const values = [7, 11];
        delete values[index];
        const copy = [...values];
        if (index === 0) return copy[0] === undefined && copy[1] === 11 ? 1 : 3;
        return copy[0] === 7 && copy[1] === undefined ? 2 : 3;
    }

    static symbolicWriteThenDelete(index: number): number {
        if (index !== 0 && index !== 1) return 0;
        const values = new Array<number>(2);
        values[index] = 7;
        delete values[0];
        const copy = [...values];
        return copy[0] === undefined && (index === 0 ? copy[1] === undefined : copy[1] === 7) ? 1 : 2;
    }

    static mutateArrayPrototype(): any {
        Array.prototype[0] = 7;
        return [...[,]][0];
    }

    static mutateObjectPrototype(): any {
        Object.prototype[0] = 7;
        return [...[,]][0];
    }

    static mutatePrototypeThroughBracketAlias(): any {
        const NativeObject: any = Object;
        const name = "prototype";
        NativeObject[name][0] = 7;
        return [...[,]][0];
    }

    static setArrayPrototype(): any {
        const values = [,];
        Object.setPrototypeOf(values, { 0: 7 });
        return [...values][0];
    }

    static setArrayPrototypeThroughAliases(): any {
        const NativeObject = Object;
        const values: any = [,];
        const alias: any = values;
        NativeObject.setPrototypeOf(alias, { 0: 7 });
        return [...values][0];
    }

    static getAndMutateArrayPrototype(): any {
        const values = [,];
        const prototype = Object.getPrototypeOf(values);
        prototype[0] = 7;
        return [...values][0];
    }

    static getAndMutateObjectPrototype(): any {
        const prototype = Object.getPrototypeOf({});
        prototype[0] = 7;
        return [...[,]][0];
    }

    static setLegacyPrototype(): any {
        const values: any = [,];
        values.__proto__ = { 0: 7 };
        return [...values][0];
    }

    static freezeThenDelete(): any {
        const values = [7];
        Object.freeze(values);
        delete values[0];
        return [...values][0];
    }

    static defineIndexedProperty(): any {
        const values: any = [,];
        Object.defineProperty(values, "0", { value: 7 });
        return [...values][0];
    }

    static spreadLiteralSlice(): number {
        const values = [7, 11].slice();
        const copy = [...values];
        return copy.length === 2 && copy[0] === 7 && copy[1] === 11 ? 1 : 0;
    }

    static spreadSparseSlice(): number {
        const values = [9, 7, , 11].slice(1);
        const copy = [...values];
        return copy.length === 3 && copy[0] === 7 && copy[1] === undefined && copy[2] === 11 ? 1 : 0;
    }

    static concatSparseAlias(): number {
        const left = [7, 8];
        const right = [9, 10];
        delete left[1];
        delete right[0];

        const copy = left.concat(right, left);
        copy[0] = 11;
        right[1] = 12;

        return left[0] === 7 && copy.length === 6 && copy[0] === 11 &&
            copy[1] === undefined && copy[2] === undefined && copy[3] === 10 &&
            copy[4] === 7 && copy[5] === undefined ? 1 : 0;
    }

    static concatArgumentOrder(): number {
        const receiver = [1];

        const result = receiver.concat([receiver[0] = 2], [receiver[0] = 3]);

        return receiver[0] === 3 && result.length === 3 &&
            result[0] === 3 && result[1] === 2 && result[2] === 3 ? 1 : 0;
    }

    static concatSearchResults(): number {
        const left: number[] = [];
        const own: number[] = [];
        const right: number[] = [];
        own.push(2);
        right.push(3);

        const prefix = left.concat(own);
        const result = prefix.concat(own, right);

        return prefix.length === 1 && prefix[0] === 2 && result.length === 3 &&
            result[0] === 2 && result[1] === 2 && result[2] === 3 ? 1 : 0;
    }

    static sortRecords(): number {
        const records = [
            { key: "b", id: 1 },
            { key: "a", id: 2 },
            { key: "b", id: 3 },
            { key: "c", id: 4 },
            { key: "a", id: 5 },
        ];

        const result = records.sort((left, right) => {
            if (left.key < right.key) return -1;
            if (left.key > right.key) return 1;
            return 0;
        });

        return result === records && result[0].id === 2 && records[1].id === 5 &&
            result[2].id === 1 && records[3].id === 3 && result[4].id === 4 ? 1 : 0;
    }

    static sortNumbers(): number {
        const values = [10, 2, -1, 3, 7];

        const result = values.sort((left, right) => left - right);

        return result === values && values[0] === -1 && values[1] === 2 &&
            values[2] === 3 && values[3] === 7 && values[4] === 10 ? 1 : 0;
    }

    static sortNaN(): number {
        const values = [3, 2, 1];

        values.sort((left, right) => 0 / 0);

        return values[0] === 3 && values[1] === 2 && values[2] === 1 ? 1 : 0;
    }

    static sortNaNElement(): number {
        const values = [3, 0 / 0, 1];

        values.sort((left, right) => left - right);

        return values[0] === 3 && values[1] !== values[1] && values[2] === 1 ? 1 : 0;
    }

    static sortSingleDefined(): number {
        const values: any[] = [, undefined, 4];

        values.sort((left, right) => {
            throw 7;
        });

        return values[0] === 4 && values[1] === undefined && values[2] === undefined ? 1 : 0;
    }

    static sortSparse(): number {
        const values: any[] = [4, , undefined, 1, 3];

        values.sort((left, right) => left - right);

        return values.length === 5 && values[0] === 1 && values[1] === 3 && values[2] === 4 &&
            values[3] === undefined && values[4] === undefined ? 1 : 0;
    }

    static sortSymbolic(value: number): number {
        if (value !== -1 && value !== 0 && value !== 3) return 9;
        const values = [1, value, 0];

        values.sort((left, right) => left - right);

        return values[0] * 100 + values[1] * 10 + values[2];
    }

    static sortThrows(): number {
        const values = [4, 2, 1, 5, 3];
        try {
            values.sort((left, right) => {
                throw 7;
            });
        } catch (error) {
            return error === 7 && values[0] === 4 && values[2] === 1 ? 1 : 0;
        }
        return 0;
    }

    static shadowSort(): number {
        const values: any = [3, 1];
        values.sort = (callback: any) => 11;

        const result = values.sort((left: number, right: number) => left - right);

        return result === 11 && values[0] === 3 ? 1 : 0;
    }

    static unknownCopiedStorage(input: number[]): number {
        return [...input.slice()].length;
    }

    static fillAllHoles(): number {
        const values = new Array<number>(2);
        values.fill(7);
        const copy = [...values];
        return copy.length === 2 && copy[0] === 7 && copy[1] === 7 ? 1 : 0;
    }

    static unprovenPartialFillStorage(): number {
        const values = new Array<number>(2);
        values.fill(7, 0, 1);
        return [...values].length;
    }
}
