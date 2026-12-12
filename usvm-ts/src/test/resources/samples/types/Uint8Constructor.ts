class ByteMatrix {
    private data: Uint8Array | Uint16Array | Uint32Array;

    constructor(rows: number, columns: number, Buffer: Uint8ArrayConstructor | Uint16ArrayConstructor | Uint32ArrayConstructor = Uint32Array) {
        this.data = new Buffer(rows * columns);
    }

    check(): boolean {
        this.data[1] = 255;
        this.data[2] = -1;

        return this.data.length === 6 && this.data[0] === 0 && this.data[1] === 255 &&
            this.data[2] === 255 && this.data[5] === 0 && this.data[6] === undefined;
    }
}

class UserBuffer {
    length: number;

    constructor(length: number) {
        this.length = length + 7;
    }
}

const capturedMatrix = (size: number): boolean => {
    const Bytes = size < 255 ? Uint8Array : size < 65535 ? Uint16Array : Uint32Array;
    const matrix = new ByteMatrix(2, 3, Bytes);

    return matrix.check();
};

class Uint8Constructor {
    captured(): boolean {
        return capturedMatrix(3);
    }

    wide(): boolean {
        return capturedMatrix(256);
    }

    capturedShadow(): boolean {
        const Uint8Array = UserBuffer as unknown as Uint8ArrayConstructor;
        const make = (): number => new Uint8Array(2).length;

        return make() === 9;
    }

    localAlias(): boolean {
        const Bytes = Uint8Array;
        const values = new Bytes(3);

        values[1] = 257;
        values[2] = 128;
        values[-1] = 17;

        return Bytes === Uint8Array && values[0] === 0 && values[1] === 1 && values[2] === 128 &&
            values[-1] === undefined && values[3] === undefined;
    }

    parameter(): boolean {
        const matrix = new ByteMatrix(2, 3, Uint8Array);

        return matrix.check();
    }

    private create(Buffer: Uint8ArrayConstructor = Uint8Array): Uint8Array {
        return new Buffer(2);
    }

    defaultValue(): boolean {
        const values = this.create();

        values[0] = 250;

        return values[0] === 250 && values[1] === 0;
    }

    shadowed(): boolean {
        const Uint8Array = UserBuffer;
        const Buffer = Uint8Array;

        return new Buffer(2).length === 9;
    }

    private allocateWith(Uint8Array: Uint8ArrayConstructor): number {
        const Local = Uint8Array;

        return new Local(2).length;
    }

    typedShadow(): boolean {
        return this.allocateWith(UserBuffer as unknown as Uint8ArrayConstructor) === 9;
    }

    selected(native: boolean): boolean {
        const Buffer = native ? Uint8Array : UserBuffer;
        const array = new Buffer(2);

        return array.length === 2;
    }

    prototypeAccess(): boolean {
        const Bytes = Uint8Array;

        return Bytes.prototype !== undefined;
    }

    negative(): boolean {
        const Bytes = Uint8Array;
        try {
            new Bytes(-1);
        } catch (error) {
            return (error as Error).name === "RangeError";
        }
        return false;
    }

    oversized(): number {
        const Bytes = Uint8Array;

        return new Bytes(257).length;
    }
}
