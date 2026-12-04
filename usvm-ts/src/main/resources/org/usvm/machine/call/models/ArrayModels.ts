declare class ArrayModelPrimitives {
    static grow(receiver: any[], length: number): void;
    static allocate(length: number): any[];
    static allocateLike(receiver: any[], length: number): any[];
    static elementString(value: any): string;
    static requireDense(receiver: any[]): void;
    static prepareOwnSlots(receiver: any[]): void;
    static hasOwnSlot(receiver: any[], index: number): boolean;
}

export class ArrayModels {
    static join(receiver: any[], separator: string): string {
        const length = receiver.length;
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        let result = "";
        let index = 0;
        while (index < length) {
            if (index !== 0) result += separator;
            if (ArrayModelPrimitives.hasOwnSlot(receiver, index)) {
                const value = receiver[index];
                result += typeof value === "number"
                    ? ArrayModels.numberString(value)
                    : ArrayModelPrimitives.elementString(value);
            }
            index++;
        }
        return result;
    }

    private static numberString(value: number): string {
        if (value !== value) return "NaN";
        if (value === Infinity) return "Infinity";
        if (value === -Infinity) return "-Infinity";
        if (value === 0) return "0";

        // The primitive uses exact ECMAScript formatting for concrete values.
        // Symbolic fractions and unsafe integers remain residual.
        if (!Number.isSafeInteger(value)) return ArrayModelPrimitives.elementString(value);

        const negative = value < 0;
        let remaining = negative ? -value : value;
        let result = "";
        while (remaining > 0) {
            // For safe integers the quotient rounds by less than 0.1, so floor
            // and the subsequent exact integer subtraction recover the digit.
            const quotient = Math.floor(remaining / 10);
            const digit = remaining - quotient * 10;
            result = "0123456789"[digit] + result;
            remaining = quotient;
        }

        return negative ? "-" + result : result;
    }

    static reduce(receiver: any[], callback: (acc: any, current: any, index: number, array: any[]) => any,
                  initial: any, hasInitial: boolean): any {
        const length = receiver.length;
        ArrayModelPrimitives.prepareOwnSlots(receiver);

        let accumulator = initial;
        let index = 0;
        if (!hasInitial) {
            while (index < length && !ArrayModelPrimitives.hasOwnSlot(receiver, index)) index++;
            if (index === length) throw new TypeError("Reduce of empty array with no initial value");
            accumulator = receiver[index];
            index++;
        }
        while (index < length) {
            if (ArrayModelPrimitives.hasOwnSlot(receiver, index)) {
                accumulator = callback(accumulator, receiver[index], index, receiver);
            }
            index++;
        }
        return accumulator;
    }

    static map(receiver: any[], callback: (value: any, index: number, array: any[]) => any): any[] {
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        const result = ArrayModelPrimitives.allocate(length);
        let index = 0;
        while (index < length) {
            if (ArrayModelPrimitives.hasOwnSlot(receiver, index)) {
                result[index] = callback(receiver[index], index, receiver);
            }
            index++;
        }
        return result;
    }

    static forEach(receiver: any[], callback: (value: any, index: number, array: any[]) => any): void {
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        let index = 0;
        while (index < length) {
            if (ArrayModelPrimitives.hasOwnSlot(receiver, index)) {
                callback(receiver[index], index, receiver);
            }
            index++;
        }
    }

    static some(receiver: any[], callback: (value: any, index: number, array: any[]) => any): boolean {
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        let index = 0;
        while (index < length) {
            if (ArrayModelPrimitives.hasOwnSlot(receiver, index)) {
                if (callback(receiver[index], index, receiver)) return true;
            }
            index++;
        }
        return false;
    }

    static every(receiver: any[], callback: (value: any, index: number, array: any[]) => any): boolean {
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        let index = 0;
        while (index < length) {
            if (ArrayModelPrimitives.hasOwnSlot(receiver, index)) {
                if (!callback(receiver[index], index, receiver)) return false;
            }
            index++;
        }
        return true;
    }

    static filter(receiver: any[], callback: (value: any, index: number, array: any[]) => any): any[] {
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        const result = ArrayModelPrimitives.allocate(0);
        let index = 0;
        let outputIndex = 0;
        while (index < length) {
            if (ArrayModelPrimitives.hasOwnSlot(receiver, index)) {
                const value = receiver[index];
                if (callback(value, index, receiver)) {
                    result[outputIndex] = value;
                    outputIndex++;
                }
            }
            index++;
        }
        return result;
    }

    static find(receiver: any[], callback: (value: any, index: number, array: any[]) => any): any {
        return ArrayModels.findMatch(receiver, callback, false);
    }

    static findIndex(receiver: any[], callback: (value: any, index: number, array: any[]) => any): number {
        return ArrayModels.findMatch(receiver, callback, true);
    }

    private static findMatch(receiver: any[], callback: (value: any, index: number, array: any[]) => any,
                             returnIndex: boolean): any {
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        let index = 0;
        while (index < length) {
            const value = ArrayModelPrimitives.hasOwnSlot(receiver, index) ? receiver[index] : undefined;
            if (callback(value, index, receiver)) return returnIndex ? index : value;
            index++;
        }
        return returnIndex ? -1 : undefined;
    }

    static fromLength(length: number): any[] {
        return ArrayModelPrimitives.allocate(length);
    }

    static pop(receiver: any[]): any {
        const length = receiver.length;
        if (length === 0) {
            return undefined;
        }

        const result = receiver[length - 1];
        receiver.length = length - 1;
        return result;
    }

    static indexOf(receiver: any[], searchElement: any, fromIndex: number): number {
        const length = receiver.length;
        if (length === 0) {
            return -1;
        }

        const start = ArrayModels.normalizeRelativeIndex(fromIndex, length);
        if (start === Infinity || start >= length) {
            return -1;
        }

        let index = start >= 0 ? start : length + start;
        if (index < 0) {
            index = 0;
        }

        while (index < length) {
            if (receiver[index] === searchElement) {
                return index;
            }

            index++;
        }

        return -1;
    }

    static includes(receiver: any[], searchElement: any, fromIndex: number): boolean {
        const length = receiver.length;
        if (length === 0) {
            return false;
        }

        const start = ArrayModels.normalizeRelativeIndex(fromIndex, length);
        if (start === Infinity || start >= length) {
            return false;
        }

        let index = start >= 0 ? start : length + start;
        if (index < 0) {
            index = 0;
        }

        while (index < length) {
            const element = receiver[index];
            if (element === searchElement || (element !== element && searchElement !== searchElement)) {
                return true;
            }

            index++;
        }

        return false;
    }

    static lastIndexOf(receiver: any[], searchElement: any, fromIndex: number): number {
        const length = receiver.length;
        if (length === 0 || fromIndex === -Infinity) {
            return -1;
        }

        let start = fromIndex !== fromIndex ? 0 : fromIndex;
        if (start !== Infinity) {
            start = start < 0 ? -Math.floor(-start) : Math.floor(start);
            if (start === 0) {
                start = 0;
            }
        }
        if (start < -length) {
            return -1;
        }

        let index = start >= length ? length - 1 : (start >= 0 ? start : length + start);
        while (index >= 0) {
            if (receiver[index] === searchElement) {
                return index;
            }

            index--;
        }

        return -1;
    }

    static push(receiver: any[], first: any, second: any, third: any, count: number): number {
        const length = receiver.length;
        const resultLength = length + count;
        ArrayModelPrimitives.grow(receiver, resultLength);
        if (count >= 1) receiver[length] = first;
        if (count >= 2) receiver[length + 1] = second;
        if (count >= 3) receiver[length + 2] = third;
        return resultLength;
    }

    static fill(receiver: any[], value: any, start: number, end: number): any[] {
        const length = receiver.length;
        let index = ArrayModels.normalizeSliceIndex(start, length);
        const final = ArrayModels.normalizeSliceIndex(end, length);
        while (index < final) {
            receiver[index] = value;
            index++;
        }
        return receiver;
    }

    static reverse(receiver: any[]): any[] {
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        let lower = 0;
        while (lower < Math.floor(length / 2)) {
            const upper = length - lower - 1;
            const lowerPresent = ArrayModelPrimitives.hasOwnSlot(receiver, lower);
            const upperPresent = ArrayModelPrimitives.hasOwnSlot(receiver, upper);
            const lowerValue = receiver[lower];
            const upperValue = receiver[upper];

            if (upperPresent) receiver[lower] = upperValue;
            else delete receiver[lower];

            if (lowerPresent) receiver[upper] = lowerValue;
            else delete receiver[upper];

            lower++;
        }
        return receiver;
    }

    static unshift(receiver: any[], first: any, second: any, third: any, count: number): number {
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        const resultLength = length + count;
        ArrayModelPrimitives.grow(receiver, resultLength);
        let index = length;
        while (index > 0) {
            index--;
            const present = ArrayModelPrimitives.hasOwnSlot(receiver, index);
            if (present) receiver[index + count] = receiver[index];
            else delete receiver[index + count];
        }
        if (count >= 1) receiver[0] = first;
        if (count >= 2) receiver[1] = second;
        if (count >= 3) receiver[2] = third;
        return resultLength;
    }

    static slice(receiver: any[], start: number, end: number): any[] {
        const length = receiver.length;
        const from = ArrayModels.normalizeSliceIndex(start, length);
        const to = ArrayModels.normalizeSliceIndex(end, length);
        const count = to > from ? to - from : 0;
        const result = ArrayModelPrimitives.allocateLike(receiver, count);
        let index = 0;
        while (index < count) {
            result[index] = receiver[from + index];
            index++;
        }
        return result;
    }

    static concat(receiver: any[], other: any[]): any[] {
        const receiverLength = receiver.length;
        const otherLength = other.length;
        const result = ArrayModelPrimitives.allocateLike(receiver, receiverLength + otherLength);
        let index = 0;
        while (index < receiverLength) {
            result[index] = receiver[index];
            index++;
        }
        let otherIndex = 0;
        while (otherIndex < otherLength) {
            result[receiverLength + otherIndex] = other[otherIndex];
            otherIndex++;
        }
        return result;
    }

    private static normalizeRelativeIndex(fromIndex: number, length: number): number {
        if (fromIndex !== fromIndex) {
            return 0;
        }

        if (fromIndex === Infinity || fromIndex >= length) {
            return length;
        }

        if (fromIndex === -Infinity || fromIndex <= -length) {
            return -length;
        }

        const integer = fromIndex < 0 ? -Math.floor(-fromIndex) : Math.floor(fromIndex);
        return integer === 0 ? 0 : integer;
    }

    private static normalizeSliceIndex(index: number, length: number): number {
        if (index !== index || index === -Infinity) {
            return 0;
        }
        if (index === Infinity) {
            return length;
        }

        const integer = index < 0 ? -Math.floor(-index) : Math.floor(index);
        if (integer < 0) {
            const relative = length + integer;
            return relative < 0 ? 0 : relative;
        }
        return integer > length ? length : integer;
    }
}
