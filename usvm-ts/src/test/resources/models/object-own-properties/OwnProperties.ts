export class OwnProperties {
    static keysInNativeOrder(): number {
        const value = { z: 1, "10": 2, "2": 3, "01": 4, deleted: 5, absentValue: undefined };
        delete value.deleted;
        const keys = Object.keys(value);
        return keys.length === 5 && keys[0] === "2" && keys[1] === "10" && keys[2] === "z" &&
            keys[3] === "01" && keys[4] === "absentValue" ? 1 : 0;
    }

    static appendingAndOverwritingPreserveOrder(): number {
        const value: Record<string, number> = { first: 1, second: 2 };
        value.third = 3;
        value.first = 4;
        const entries = Object.entries(value);
        return entries.length === 3 && entries[0][0] === "first" && entries[0][1] === 4 &&
            entries[1][0] === "second" && entries[2][0] === "third" ? 1 : 0;
    }

    static valuesPreserveKindsAndIdentity(): number {
        const shared = { n: 7 };
        const values = Object.values({ flag: true, count: 42, reference: shared, missing: undefined });
        return values.length === 4 && values[0] === true && values[1] === 42 &&
            values[2] === shared && values[3] === undefined ? 1 : 0;
    }

    static entriesFromSparseArray(): number {
        const values = [42, 13, 7];
        delete values[1];
        const entries = Object.entries(values);
        return entries.length === 2 && entries[0][0] === "0" && entries[0][1] === 42 &&
            entries[1][0] === "2" && entries[1][1] === 7 ? 1 : 0;
    }

    static hasOwnDistinguishesUndefinedAndHoles(): number {
        const value = { missing: undefined };
        const array = [0, 1];
        delete array[0];
        return Object.hasOwn(value, "missing") && !Object.hasOwn(value, "toString") &&
            !Object.hasOwn(array, 0) && Object.hasOwn(array, 1) && Object.hasOwn(array, "length") ? 1 : 0;
    }

    static primitiveEnumerability(): number {
        const values = Object.values("\uD83D\uDE42");
        return values.length === 2 && values[0] === "\uD83D" && values[1] === "\uDE42" &&
            Object.keys(42).length === 0 && Object.keys(false).length === 0 ? 1 : 0;
    }

    static nullishThrows(): number {
        let errors = 0;
        try { Object.keys(undefined as any); } catch { errors++; }
        try { Object.values(null as any); } catch { errors++; }
        try { Object.entries(undefined as any); } catch { errors++; }
        try { Object.hasOwn(null as any, "x"); } catch { errors++; }
        return errors === 4 ? 1 : 0;
    }

    static projectObjectRetainsItsMethod(): number {
        const Object = new UserObject();
        return Object.keys({ id: 2 }) === 17 ? 1 : 0;
    }

    static reinsertedKeyOrder(): number {
        const value = { a: 1, b: 2 };
        delete value.a;
        value.a = 3;
        const keys = Object.keys(value);
        return keys[0] === "b" && keys[1] === "a" ? 1 : 0;
    }
}

class UserObject {
    keys(_: object): number { return 17; }
}
