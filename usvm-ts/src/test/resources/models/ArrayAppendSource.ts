export class ArrayAppendSource {
    static appendToEmpty(): number {
        const values: number[] = [];
        values[0] = 7;
        values[values.length] = 11;
        return values.length === 2 && values[0] === 7 && values[1] === 11 ? 1 : 0;
    }

    static appendThroughMixedAlias(): number {
        const values = [7];
        const alias: any[] = values;
        alias[alias.length] = null;
        alias[alias.length] = true;
        return values.length === 3 && alias[0] === 7 && alias[1] === null && alias[2] === true ? 1 : 0;
    }

    static overwriteAtCapacity(): number {
        const values = [1, 2, 3];
        values[0] = 7;
        return values.length === 3 && values[0] === 7 && values[2] === 3 ? 1 : 0;
    }

    static appendAfterTruncate(): number {
        const values = [1, 2, 3];
        values.length = 1;
        values[values.length] = 7;
        return values.length === 2 && values[1] === 7 && values[2] === undefined ? 1 : 0;
    }

    static readAndWriteBracketLength(): number {
        const values = [7, 11];
        const key = "length";
        const alias: any = values;
        if (values["length"] !== 2 || values[key] !== 2 || alias[key] !== 2) return 0;
        alias[key] = 1;
        values["length"] = 3;
        return values.length === 3 && values[0] === 7 && values[1] === undefined && values[2] === undefined ? 1 : 0;
    }

    static shrinkAndRegrowThroughAlias(): number {
        const values = [7, 11, 13];
        const alias: any[] = values;
        alias[1] = true;
        alias.length = 1;
        values.length = 3;

        if (alias[1] !== undefined || values[2] !== undefined) return 0;
        alias[2] = null;
        const copy = [...values];

        return alias.length === 3 && copy[0] === 7 && copy[1] === undefined && copy[2] === null ? 1 : 0;
    }

    static assignSymbolicLength(length: number): number {
        if (length !== 1 && length !== 3) return 0;
        const values = [7, 11];

        values.length = length;
        if (values.length !== length) return -1;
        values.length = 3;

        if (values[0] !== 7 || values[2] !== undefined) return -1;
        if (values[1] === undefined) return 1;
        return values[1] === 11 ? 3 : -1;
    }

    static appendBeyondCapacity(): number {
        const values = [1, 2, 3];
        values[values.length] = 7;
        return values.length;
    }

    static sparseGrowth(): number {
        const values = [1];
        values[2] = 7;
        return values.length === 3 && values[0] === 1 && values[1] === undefined && values[2] === 7 ? 1 : 0;
    }
}
