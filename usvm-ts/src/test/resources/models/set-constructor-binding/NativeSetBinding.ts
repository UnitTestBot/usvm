export class NativeSetBinding {
    static sizeAndMembership(): number {
        const values = new Set();
        values.add(5);
        values.add(5);
        values.add(19);

        return values.size * 100 + (values.has(19) ? 19 : 0);
    }

    static replacedGlobal(): number {
        Set = function replacement() { return { marker: 23 }; } as unknown as SetConstructor;
        const result = new Set() as unknown as { marker: number };
        return result.marker;
    }

    static replacedViaGlobalAlias(): number {
        const scope = globalThis;
        scope.Set = function replacement() { return { marker: 103 }; } as unknown as SetConstructor;
        const result = new Set() as unknown as { marker: number };
        return result.marker;
    }

    static replacedViaReflection(): number {
        Reflect.set(globalThis, "Set", function replacement() { return { marker: 107 }; });
        const result = new Set() as unknown as { marker: number };
        return result.marker;
    }
}
