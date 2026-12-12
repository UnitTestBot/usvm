class Int32ArrayFrom {
    signed(): boolean {
        const values = Int32Array.from([2147483647, 2147483648, -2147483649, 4294967295, 4294967296, -3.75]);

        return values.length === 6 && values.byteLength === 24 && values.buffer.byteLength === 24 &&
            values[0] === 2147483647 && values[1] === -2147483648 && values[2] === 2147483647 &&
            values[3] === -1 && values[4] === 0 && values[5] === -3;
    }

    independent(): boolean {
        const source = [5, 7];
        const values = Int32Array.from(source);

        source[0] = 19;
        values[1] = 4294967295;

        return values[0] === 5 && source[1] === 7 && values[1] === -1 &&
            values[-1] === undefined && values[2] === undefined;
    }

    sharedBuffer(): boolean {
        const values = Int32Array.from([1, 2]);
        const bytes = new Uint8Array(values.buffer);

        bytes[4] = 255;
        bytes[5] = 255;
        bytes[6] = 255;
        bytes[7] = 255;

        return bytes.length === 8 && values[0] === 1 && values[1] === -1;
    }

    empty(): boolean {
        const values = new Int32Array(0);

        return values.length === 0 && values[0] === undefined;
    }

    shadowed(): boolean {
        const Int32Array = { from: (xs: number[]) => [xs[0] + 1] };

        return Int32Array.from([7])[0] === 8;
    }

    lookup(word: number): number {
        const versions = Int32Array.from([0x07c94, 0x085bc, 0x09a99]);
        for (let i = 0; i < versions.length; i++) {
            if (versions[i] === word) return i + 7;
        }

        return -1;
    }

    withMapper(): number {
        return Int32Array.from([1], x => x + 1)[0];
    }

    sparse(): number {
        const source = [4, 5];
        delete source[0];

        return Int32Array.from(source)[0];
    }

    oversized(): number {
        const source = [
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
            17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32,
            33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48,
            49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64,
            65,
        ];

        return Int32Array.from(source).length;
    }
}
