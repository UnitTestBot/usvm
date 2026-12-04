export class PrimitiveStringMethods {
    static hex(value: number): string {
        if (value !== 0 && value !== 255 && value !== -16 && value !== 9007199254740991) return "";
        const actual = value.toString(16);
        if (value === 0 && actual !== "0") throw new Error("zero");
        if (value === 255 && actual !== "ff") throw new Error("positive");
        if (value === -16 && actual !== "-10") throw new Error("negative");
        if (value === 9007199254740991 && actual !== "1fffffffffffff") throw new Error("safe maximum");
        return actual;
    }

    static decimal(value: number): string {
        if (value !== 42 && value !== -123 && value !== 9007199254740991) return "";
        const actual = value.toString();
        if (value === 42 && actual !== "42") throw new Error("positive");
        if (value === -123 && actual !== "-123") throw new Error("negative");
        if (value === 9007199254740991 && actual !== "9007199254740991") throw new Error("safe maximum");
        return actual;
    }

    static literals(): string {
        const nan = (0 / 0).toString(16);
        const positive = (1 / 0).toString(16);
        const negative = (-1 / 0).toString(16.9);
        const value = (-0).toString();
        const decimal = (1.25).toString();
        if (nan !== "NaN" || positive !== "Infinity" || negative !== "-Infinity") throw new Error("specials");
        if (value !== "0" || decimal !== "1.25") throw new Error("decimal");
        return "ok";
    }

    static padding(): string {
        if ("x".padStart(6, "ab") !== "ababax") throw new Error("repetition");
        if ("x".padStart(3.9) !== "  x") throw new Error("default");
        if ("x".padStart(2, "😀") !== "\ud83dx") throw new Error("code unit");
        if ("x".padStart(1, new UnusedFiller() as unknown as string) !== "x") throw new Error("no coercion");
        if ("x".padStart(1e6, "") !== "x") throw new Error("empty fill");
        if ("x".padStart(0 / 0, "f") !== "x") throw new Error("not a number");
        return "ok";
    }

    static backingIdentity(value: string): string {
        if (value.toString() !== value) throw new Error("identity");
        return value;
    }

    static projectMethod(): string {
        const actual = new ProjectNumber().toString();
        if (actual !== "from project") throw new Error("override");
        return actual;
    }

    static radix36(value: number): string {
        return value.toString(36);
    }

    static rejected(value: number): string {
        if (value !== 255) return "";
        try {
            return value.toString(1);
        } catch (error) {
            return "range error";
        }
    }
}

class ProjectNumber {
    toString(): string {
        return "from project";
    }
}

class UnusedFiller {
    toString(): string {
        throw new Error("unused");
    }
}
