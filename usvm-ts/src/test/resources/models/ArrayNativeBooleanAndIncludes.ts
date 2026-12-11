class ArraySearchKey {
    value: number;

    constructor(value: number) {
        this.value = value;
    }
}

class ArrayIncludesHolder {
    items: ArraySearchKey[];

    constructor(items: ArraySearchKey[]) {
        this.items = items;
    }

    containsAll(other: ArrayIncludesHolder): boolean {
        return other.items.every((key) => this.items.includes(key));
    }
}

class ProjectIncludes {
    includes(value: number): boolean {
        return value === 3;
    }
}

class ArrayNativeBooleanAndIncludes {
    static filterNative(input: boolean): number {
        const tag = input ? "demo" : "";
        const tokens = (" " + tag + " tail ").split(" ").map((token) => token).filter(Boolean);
        return tokens.length;
    }

    static filterNativeAliasAndHoles(): boolean {
        const marker = { value: 1 };
        const values: any[] = [false, 0, -0, NaN, "", null, undefined, , marker, "tail"];
        const predicate = Boolean;
        const result = values.filter(predicate);
        return result.length === 2 && result[0] === marker && result[1] === "tail";
    }

    static filterShadowedBoolean(): boolean {
        const observed = { calls: 0 };
        const Boolean = <T>(value?: T): boolean => {
            observed.calls++;
            return value === "";
        };
        const result = ["", "tail"].filter(Boolean);
        return result.length === 1 && result[0] === "" && observed.calls === 2;
    }

    static filterReplacedGlobalBoolean(): boolean {
        const original = Boolean;
        const observed = { calls: 0 };
        globalThis.Boolean = ((value: unknown) => {
            observed.calls++;
            return !value;
        }) as BooleanConstructor;

        const result = [0, 1, 2].filter(Boolean);
        globalThis.Boolean = original;
        return result.length === 1 && result[0] === 0 && observed.calls === 3;
    }

    static filterShadowedGlobalThis(): boolean {
        const globalThis = { Boolean: true };
        globalThis.Boolean = false;

        const result = [0, 1, 2].filter(Boolean);
        return !globalThis.Boolean && result.length === 2 && result[0] === 1 && result[1] === 2;
    }

    private static replaceBoolean(): void {
        Boolean = ((value: unknown) => !value) as BooleanConstructor;
    }

    static filterAfterCall(replace: boolean): number {
        if (replace) ArrayNativeBooleanAndIncludes.replaceBoolean();
        return [0, 1, 2].filter(Boolean).length;
    }

    static filterSavedPredicate(): boolean {
        const predicate = Boolean;
        ArrayNativeBooleanAndIncludes.replaceBoolean();
        return [0, 1, 2].filter(predicate).length === 2;
    }

    static filterBooleanParameter(): boolean {
        return ArrayNativeBooleanAndIncludes.filterWithParameter(<T>(value?: T) => value === "");
    }

    private static filterWithParameter(Boolean: <T>(value?: T) => boolean): boolean {
        const result = ["", "tail"].filter(Boolean);
        return result.length === 1 && result[0] === "";
    }

    static includesReferenceInCallback(useSameKey: boolean): boolean {
        const key = new ArraySearchKey(1);
        const wanted = useSameKey ? key : new ArraySearchKey(1);
        const container = new ArrayIncludesHolder([key]);
        return container.containsAll(new ArrayIncludesHolder([wanted]));
    }

    static includesTrackedHoles(): boolean {
        const numbers = [10, 20];
        delete numbers[0];
        const flags = [true, true];
        delete flags[0];

        return numbers.includes(undefined) && !numbers.includes(0) && !numbers.includes(undefined, 1) &&
            flags.includes(undefined) && !flags.includes(false);
    }

    static includesProjectMethod(): boolean {
        const values = new ProjectIncludes();
        return values.includes(3) && !values.includes(1);
    }
}
