export class ByteBufferContract {
    static identity(): string {
        const buffer = new ArrayBuffer(6);
        const bytes = new Uint8Array(buffer, 1, 4);
        const view = new DataView(buffer, 1, 4);
        if (bytes.buffer !== buffer || view.buffer !== buffer) throw new Error("buffer");
        if (buffer.byteLength !== 6 || view.byteLength !== 4 || bytes.byteLength !== 4) throw new Error("length");
        if (bytes.byteOffset !== 1 || view.byteOffset !== 1 || bytes.length !== 4) throw new Error("offset");
        if (view.getUint32(0) !== 0) throw new Error("zero");
        view.setUint32(0, 0x12345678);
        if (bytes[0] !== 0x12 || bytes[3] !== 0x78) throw new Error("big endian");
        if (view.getUint32(0, true) !== 0x78563412) throw new Error("little endian");
        const tail = bytes.subarray(-2, Infinity);
        if (tail.byteOffset !== 3 || tail.length !== 2) throw new Error("subarray");
        const defaultEnd = bytes.subarray(1, undefined);
        if (defaultEnd.byteOffset !== 2 || defaultEnd.length !== 3) throw new Error("default end");
        tail[0] = 259;
        if (view.getUint16(2) !== 0x0378) throw new Error("aliased write");
        tail[2] = 99;
        if (tail[2] !== undefined) throw new Error("past end");
        if (bytes[2] !== 3) throw new Error("integer wrap");
        return "ok";
    }

    static rejectInvalid(): string {
        let errors = 0;
        try {
            new ArrayBuffer(-1);
        } catch (error) {
            if ((error as Error).name !== "RangeError") throw error;
            errors++;
        }
        const bytes = new Uint8Array(2.8);
        try {
            new DataView(bytes.buffer, 3);
        } catch (error) {
            if ((error as Error).name !== "RangeError") throw error;
            errors++;
        }
        const view = new DataView(bytes.buffer);
        try {
            view.setUint32(0, 123);
        } catch (error) {
            if ((error as Error).name !== "RangeError") throw error;
            errors++;
        }
        try {
            view.getUint16(true as unknown as number);
        } catch (error) {
            if ((error as Error).name !== "RangeError") throw error;
            errors++;
        }
        if (errors !== 4 || bytes[0] !== 0 || view.getUint8(1) !== 0) throw new Error("range");
        return "ok";
    }

    static shadowAndDeleteMethod(): string {
        const bytes = new Uint8Array(1);
        const view = new DataView(bytes.buffer);
        view.setUint8(0, 7);
        view.getUint8 = (_index: number) => 33;
        if (view.getUint8(0) !== 33) throw new Error("shadow");
        delete (view as { getUint8?: (index: number) => number }).getUint8;
        if (view.getUint8(0) !== 7) throw new Error("delete shadow");
        return "ok";
    }

    static deleteInheritedMethod(): string {
        const bytes = new Uint8Array(1);
        const view = new DataView(bytes.buffer);
        view.setUint8(0, 7);
        delete (view as { getUint8?: (index: number) => number }).getUint8;
        if (view.getUint8(0) !== 7) throw new Error("delete inherited method");
        return "ok";
    }

    static smallIntegers(): string {
        const array = new Uint8Array(4);
        const view = new DataView(array.buffer);
        view.setUint8(0, -1.5);
        if (array["0"] !== 255) throw new Error("byte conversion");
        view.setUint16(1, 128960, true);
        if (array[1] !== 192 || array[2] !== 247) throw new Error("little endian word");
        array["0"] = 1;
        array["-0"] = 25;
        if (view.getUint8(0) !== 1 || array["-0"] !== undefined) throw new Error("canonical key");
        return "ok";
    }

    static floatBits(): string {
        const array = new Uint8Array(8);
        const view = new DataView(array.buffer);
        view.setFloat32(0, -0, true);
        if (view.getUint32(0, true) !== 0x80000000) throw new Error("negative zero");
        view.setFloat64(0, -1.25, false);
        if (view.getUint32(0, false) !== 0xbff40000 || view.getUint32(4) !== 0) throw new Error("double");
        return "ok";
    }
}
