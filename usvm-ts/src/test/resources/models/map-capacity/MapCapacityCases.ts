class ProjectCollection {
    map(value: number): number {
        return value + 1;
    }
}

export class MapCapacityCases {
    static sparseMutationAndUndefined(): number {
        const values = [3, 5, 7, 9, 11, 13, 15, 17, 19, 21, 23, 25, 27, 29, 31, 33, undefined];
        delete values[1];
        const observed = { count: 0, sawUndefined: false };
        const result = values.map((value, index, receiver) => {
            if (receiver !== values || index === 1 || index === 2) throw 101;
            if (index === 0) delete receiver[2];
            observed.count++;
            return value === undefined ? undefined : value + index;
        });

        result.map((value, index) => {
            if (index === 1 || index === 2) throw 102;
            if (index === 16 && value === undefined) observed.sawUndefined = true;
            return value;
        });

        return result.length === 17 && result[0] === 3 && result[3] === 12 &&
            observed.count === 15 && observed.sawUndefined ? 1 : 0;
    }

    static atCapacity(): number {
        const values = [
            3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 11,
        ];
        const result = values.map((value, index) => value + index);
        return result.length === 64 && result[0] === 3 && result[63] === 74 ? 1 : 0;
    }

    static aboveCapacity(): number {
        const values = [
            3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            11,
        ];
        const result = values.map((value, index) => value + index);
        return result.length === 65 && result[64] === 75 ? 1 : 0;
    }

    static customMap(): number {
        const collection = new ProjectCollection();
        return collection.map(1) === 2 ? 1 : 0;
    }

    static unrelatedArrayRoutine(): number {
        const values = [
            3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 11,
        ];
        const reversed = values.reverse();
        return reversed === values && values[0] === 11 && values[63] === 3 ? 1 : 0;
    }
}
