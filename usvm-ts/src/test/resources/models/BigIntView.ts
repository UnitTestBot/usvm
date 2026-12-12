export class BigIntView {
    static read(): bigint {
        const bytes = new Uint8Array(12);
        const view = new DataView(bytes.buffer, 2, 9);
        bytes[3] = 128;
        bytes[10] = 1;
        return view.getBigUint64(1);
    }

    static arithmetic(): boolean {
        const view = new DataView(new ArrayBuffer(8));
        view.setFloat64(0, -1.25);
        const bits = view.getBigUint64(0);
        const exponent = Number((bits >> 52n) & 0x7ffn);
        const fraction = bits & 0xfffffffffffffn;
        const significand = fraction | 0x10000000000000n;
        return exponent === 1023 && significand * 3n === 0x3c000000000000n;
    }

    static signed(): boolean {
        const view = new DataView(new ArrayBuffer(8));
        view.setUint32(0, 0xffffffff);
        view.setUint32(4, 0xffffffff);
        return view.getBigInt64(0) === -1n && view.getBigUint64(0, true) === 0xffffffffffffffffn;
    }

    static floats(): boolean {
        const view = new DataView(new ArrayBuffer(8));
        view.setFloat64(0, -0);
        if (view.getBigInt64(0) !== -0x8000000000000000n) return false;
        view.setFloat64(0, 5e-324, true);
        if (view.getBigUint64(0) !== 0x0100000000000000n) return false;
        view.setFloat64(0, -Infinity);
        return view.getBigUint64(0) === 0xfff0000000000000n;
    }

    static endian(little: boolean): bigint {
        const view = new DataView(new ArrayBuffer(8));
        view.setUint8(0, 128);
        const bits = view.getBigInt64(0.75, little);
        if (bits < 0n) return bits - 1n;
        return bits + 1n;
    }

    static updates(): boolean {
        let x = 9007199254740993n;
        const previous = x++;
        x -= 9007199254741005n;
        const next = --x;
        x /= 5n;
        return previous === 9007199254740993n && next === -12n && x === -2n && next % 5n === -2n;
    }

    static shifts(): boolean {
        let x = -9n;
        x <<= -1n;
        if (x !== -5n) return false;
        x >>= -3n;
        if (x !== -40n || (~x ^ 3n) !== 36n) return false;
        if ((x >> 128n) !== -1n || (1n << -128n) !== 0n) return false;
        return (-1n << 127n) === -170141183460469231731687303715884105728n;
    }

    static conversions(): boolean {
        const value = BigInt(-31);
        if (!value || typeof value !== "bigint" || !(!0n)) return false;
        if (Number(9007199254740993n) !== 9007199254740992) return false;
        if (BigInt(true) !== 1n || BigInt(value) !== -31n) return false;
        return value !== (-31 as unknown as bigint) && String(value) === "-31";
    }

    static fromInput(x: bigint): boolean {
        if (x === 170141183460469231731687303715884105727n) return false;
        if (x + 1n === 9007199254740994n) return true;
        return false;
    }

    static shadowedCapture(): boolean {
        const Number: (n?: any) => number = (_n?: any) => 42;
        const use = (): number => Number(1n);
        return use() === 42;
    }

    static savedIdentity(): boolean {
        const saved = Number;
        const check = (): boolean => saved === Number;

        return check();
    }

    static savedCall(): boolean {
        const f = Number;
        return f(1n) === 1;
    }

    static savedDynamicCall(): boolean {
        const f: any = Number;
        const check = (): boolean => f(1n) === 1;

        return check();
    }

    static bigintCast(): bigint {
        return 1n as bigint;
    }

    static unsupportedCast(): number {
        return 1n as unknown as number;
    }

    static capturedTypeof(): boolean {
        const check = (): boolean => typeof Number === "function"
            && typeof BigInt === "function" && typeof String === "function";

        return check();
    }

    static capturedGlobal(): boolean {
        const use = (value: number): bigint => BigInt(value);
        return use(37) === 37n;
    }

    static shadowed(): boolean {
        const Number: (n?: any) => number = (_n?: any) => 42;
        const BigInt: (n: bigint | boolean | number | string) => bigint = (_n) => 43n;
        return Number(0n) === 42 && BigInt(0) === 43n;
    }

    static userView(): boolean {
        const view = new UserView();
        return view.getBigUint64(0) === 17n;
    }

    static tuple(): boolean {
        const pair: [bigint, number] = [0x1fffffffffffffn, 3];
        const [mantissa, exponent] = pair;
        let product = mantissa * mantissa;
        product <<= BigInt(exponent + 1);
        return (product >> 4n) === 0x3ffffffffffffc0000000000001n;
    }

    static compareNumbers(): boolean {
        const beyondSafe = 9007199254740993n as unknown as number;
        const negative = -2n as unknown as number;
        if (beyondSafe == 9007199254740992 || beyondSafe <= 9007199254740992) return false;
        if (9007199254740992 >= beyondSafe || Infinity <= beyondSafe) return false;
        if (negative >= -1.5 || negative <= -2.5 || -2.5 > negative) return false;
        if (negative < NaN || negative >= NaN || negative == NaN) return false;
        return negative == -2 && -Infinity < negative;
    }

    static splitAndAlign(): boolean {
        const view = new DataView(new ArrayBuffer(8));
        const parts = (value: number): [bigint, number] => {
            view.setFloat64(0, value);
            const word = view.getBigUint64(0);
            const exponent = Number((word >> 52n) & 0x7ffn);
            const fraction = word & 0xfffffffffffffn;
            return exponent ? [fraction | 0x10000000000000n, exponent - 1075] : [fraction, -1074];
        };
        const [first, a] = parts(1.5);
        const [second, b] = parts(3);
        return (first << BigInt(b - a)) === second * 2n;
    }

    static shiftInput(distance: bigint): bigint {
        if (distance < -1n || distance > 1n) return 0n;
        const shifted = 4n << distance;
        if (shifted < 4n) return shifted;
        if (shifted > 4n) return shifted;
        return 4n;
    }

    static addInput(value: bigint): bigint {
        return value + 1n;
    }

    static arrayInput(values: bigint[]): bigint {
        return values[0];
    }

    static pastEnd(): bigint {
        const view = new DataView(new ArrayBuffer(16), 3, 8);
        return view.getBigUint64(1);
    }

    static badOffset(): bigint {
        const view = new DataView(new ArrayBuffer(8));
        return view.getBigInt64(0n as unknown as number);
    }

    static mixed(): bigint {
        return 1n + (1 as unknown as bigint);
    }

    static unsignedShift(): number {
        return (1n as unknown as number) >>> (1n as unknown as number);
    }

    static divisionByZero(): bigint {
        return 12n / 0n;
    }

    static rethrowDivisionByZero(): bigint {
        try {
            return 1n / 0n;
        } catch (error) {
            throw error;
        }
    }

    static fraction(): bigint {
        return BigInt(1.5);
    }

    static infinite(): bigint {
        return BigInt(Infinity);
    }

    static numberOverflow(): bigint {
        return BigInt(1e40);
    }

    static shiftOverflow(): bigint {
        return 1n << 127n;
    }

    static productOverflow(): bigint {
        return 0x10000000000000000n * 0x10000000000000000n;
    }

    static divisionOverflow(): bigint {
        return -170141183460469231731687303715884105728n / -1n;
    }

    static literalOverflow(): bigint {
        return 170141183460469231731687303715884105728n;
    }
}

class UserView {
    private counter: bigint = 51n;

    getBigUint64(_offset: number): bigint {
        this.counter /= 3n;
        return this.counter;
    }
}
