class CustomStringValue {
    toString(): string {
        return "custom";
    }
}

export class SparseJoinReduce {
    static joinHolesAndUndefined(): number {
        const values = ["a", "removed", "", undefined, "z"];
        delete values[1];

        return values.join("|") === "a||||z" && values.join(undefined) === "a,,,,z" ? 1 : 0;
    }

    static joinPrimitiveValues(): number {
        const values = [true, null, -7, false, undefined, 1.5];

        return values.join("/") === "true//-7/false//1.5" ? 1 : 0;
    }

    static reduceWithoutInitial(): number {
        const values = [99, 3, 7, 11];
        delete values[0];
        const got = values.reduce((total, value, index, receiver) => {
            if (receiver !== values || index !== 2) throw new Error("callback arguments");
            delete receiver[3];
            receiver[4] = 17;
            return total * 10 + value;
        });

        return got === 37 && values[4] === 17 ? 1 : 0;
    }

    static reduceWithUndefined(): number {
        const values = [4, 5];
        const got = values.reduce<number | undefined>((total, value, index) => {
            if (index === 0) return total === undefined ? 4 : 0;
            return total === 4 ? value : 0;
        }, undefined);

        return got === 5 ? 1 : 0;
    }

    static reduceAllHolesWithInitial(): number {
        const values = [3, 5];
        delete values[0];
        delete values[1];

        return values.reduce(() => { throw new Error("callback"); }, 13) === 13 ? 1 : 0;
    }

    static reduceAllHolesWithoutInitial(): number {
        const values = [3, 5];
        delete values[0];
        delete values[1];

        try {
            values.reduce(() => { throw new Error("callback"); });
        } catch (error) {
            return error.name === "TypeError" && error.message === "Reduce of empty array with no initial value" ? 1 : 0;
        }
        return 0;
    }

    static reduceThrowsAfterTruncation(): number {
        const values = [3, 5, 7];
        try {
            values.reduce((total, value, index, receiver) => {
                if (index === 0) receiver.length = 2;
                if (index === 1) throw 31;
                return total + value;
            }, 0);
        } catch (error) {
            return error === 31 && values.length === 2 ? 1 : 0;
        }
        return 0;
    }

    static unsupportedJoinConversion(): number {
        const values = [new CustomStringValue()];
        return values.join() === "custom" ? 1 : 0;
    }
}
