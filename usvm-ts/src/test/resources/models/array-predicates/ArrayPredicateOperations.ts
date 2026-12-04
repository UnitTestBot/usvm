import { keepOdd } from "./Predicates.ts";

class CustomPredicateCollection {
    some(callback: (value: number) => boolean): boolean {
        return callback(17);
    }
}

export class ArrayPredicateOperations {
    static someStopsOnTruthy(): number {
        const values = [3, 5, 7, 11];
        delete values[1];
        const observed = { visited: 0 };

        const accepted = values.some((value, index, receiver) => {
            if (receiver !== values || index === 3) throw 101;
            observed.visited += index + 1;
            return value === 7 ? "yes" : "";
        }, undefined);

        return accepted && observed.visited === 4 ? 1 : 0;
    }

    static everyStopsOnFalsy(): number {
        const values = [3, 5, 7, 11];
        delete values[1];
        const observed = { visited: 0 };

        const accepted = values.every(function (this: void, value, index) {
            if (this !== undefined || index === 3) throw 102;
            observed.visited += index + 1;
            return value === 7 ? 0 : value;
        });

        return !accepted && observed.visited === 4 ? 1 : 0;
    }

    static everyUsesOriginalLength(): number {
        const values = [2, 4];
        const accepted = values.every((value, index, receiver) => {
            if (index === 0) receiver[receiver.length] = 0;
            return value > 0;
        });

        return accepted && values.length === 3 ? 1 : 0;
    }

    static filterCompactsVisitedValues(): number {
        const values = [3, 4, 5, 6, 7, 11];
        delete values[1];
        const observed = { visited: 0 };

        const kept = values.filter((value, index, receiver) => {
            if (receiver !== values) throw 103;
            observed.visited = observed.visited * 10 + index + 1;
            if (index === 0) {
                receiver[0] = 99;
                receiver[2] = 13;
                receiver.length = 5;
            }
            return value === 13 ? 0 : value;
        });

        const compacted = kept.length === 3 && kept[0] === 3 && kept[1] === 6 && kept[2] === 7;
        return compacted && observed.visited === 1345 ? 1 : 0;
    }

    static filterCallsNamedImport(): number {
        const values = [2, 3, 4, 5];
        const kept = values.filter(keepOdd);
        return kept.length === 2 && kept[0] === 3 && kept[1] === 5 ? 1 : 0;
    }

    static findVisitsHolesAndReturnsOriginalValue(): number {
        const values = [3, 5, 7, 11];
        delete values[1];
        const observed = { visited: 0 };

        const match = values.find((value, index, receiver) => {
            if (receiver !== values || index === 3) throw 108;
            observed.visited = observed.visited * 10 + index + 1;
            if (index === 0) receiver[2] = 13;
            if (index === 1 && value !== undefined) throw 109;
            if (index !== 2) return "";
            receiver[2] = 17;
            return "found";
        });

        return match === 13 && observed.visited === 123 && values[2] === 17 ? 1 : 0;
    }

    static findIndexVisitsTruncatedSlots(): number {
        const values = [3, 5, 7, 11];
        const observed = { visited: 0 };

        const match = values.findIndex((value, index, receiver) => {
            observed.visited = observed.visited * 10 + index + 1;
            if (index === 0) receiver.length = 1;
            if (index > 0 && value !== undefined) throw 110;
            return index === 2;
        });

        return match === 2 && observed.visited === 123 && values.length === 1 ? 1 : 0;
    }

    static findIndexIgnoresAppendedSlots(): number {
        const values = [3, 5];
        const match = values.findIndex((value, index, receiver) => {
            if (index === 0) receiver[2] = 7;
            return value === 7;
        });

        return match === -1 && values.length === 3 ? 1 : 0;
    }

    static findReturnsUndefinedWithoutMatch(): number {
        const values = [3, 5];
        return values.find(() => false) === undefined ? 1 : 0;
    }

    static callbackThrows(): number {
        const observed = { total: 0 };
        try {
            [3, 5].some((value) => {
                observed.total += value;
                throw 107;
            });
            return 0;
        } catch (error) {
            return error === 107 && observed.total === 3 ? 1 : 0;
        }
    }

    static nonUndefinedThisArg(): number {
        [3].some(function () { return true; }, {});
        return 1;
    }

    static overCapacity(): number {
        const values = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16];
        return values.every(() => true) ? 1 : 0;
    }

    static projectSome(): number {
        const values = new CustomPredicateCollection();
        return values.some((value) => value === 17) ? 1 : 0;
    }
}
