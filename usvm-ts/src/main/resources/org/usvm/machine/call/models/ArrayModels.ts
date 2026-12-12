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
        let result = "";
        let index = 0;
        while (index < length) {
            if (index !== 0) result += separator;
            const value = receiver[index];
            result += typeof value === "number"
                ? ArrayModels.numberString(value)
                : ArrayModelPrimitives.elementString(value);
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
        if (length === 0 && !hasInitial) throw new TypeError("Reduce of empty array with no initial value");

        let accumulator = initial;
        let index = 0;
        if (!hasInitial) {
            accumulator = receiver[0];
            index = 1;
        }
        while (index < length) {
            accumulator = callback(accumulator, receiver[index], index, receiver);
            // Element mutation is supported. Structural mutation/deletion remains residual
            // until the engine can represent HasProperty for holes after arbitrary callbacks.
            ArrayModelPrimitives.requireDense(receiver);
            index++;
        }
        return accumulator;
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

    static sort(receiver: any[], compare: (left: any, right: any) => number): any[] {
        // Snapshot own elements before comparing. An exception must leave the receiver untouched.
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        const work = ArrayModelPrimitives.allocateLike(receiver, length);
        let count = 0;
        let present = 0;
        for (let i = 0; i < length; i++) {
            if (ArrayModelPrimitives.hasOwnSlot(receiver, i)) {
                present++;
                const value = receiver[i];
                if (value !== undefined) {
                    work[count] = value;
                    count++;
                }
            }
        }

        if (count > 1) ArrayModels.sortDefined(work, count, compare);

        let index = 0;
        while (index < count) {
            receiver[index] = work[index];
            index++;
        }
        while (index < present) {
            receiver[index] = undefined;
            index++;
        }
        while (index < length) {
            delete receiver[index];
            index++;
        }
        return receiver;
    }

    private static sortDefined(work: any[], count: number, compare: (left: any, right: any) => number): void {
        // For bounded arrays Node 22 detects one run, then extends it by stable binary insertion.
        // A descending run must be strict. Equal keys and NaN compare as ties.
        const descending = compare(work[1], work[0]) < 0;
        let run = 2;
        while (run < count) {
            const less = compare(work[run], work[run - 1]) < 0;
            if (less !== descending) break;
            run++;
        }
        if (descending) {
            let left = 0;
            let right = run - 1;
            while (left < right) {
                const saved = work[left];
                work[left] = work[right];
                work[right] = saved;
                left++;
                right--;
            }
        }

        while (run < count) {
            const pivot = work[run];
            let low = 0;
            let high = run;
            while (low < high) {
                const middle = Math.floor((low + high) / 2);
                if (compare(pivot, work[middle]) < 0) high = middle;
                else low = middle + 1;
            }
            let target = run;
            while (target > low) {
                work[target] = work[target - 1];
                target--;
            }
            work[low] = pivot;
            run++;
        }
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
        ArrayModelPrimitives.prepareOwnSlots(receiver);
        const length = receiver.length;
        const from = ArrayModels.normalizeSliceIndex(start, length);
        const to = ArrayModels.normalizeSliceIndex(end, length);
        const count = to > from ? to - from : 0;
        const result = ArrayModelPrimitives.allocateLike(receiver, count);
        let index = 0;
        while (index < count) {
            const sourceIndex = from + index;
            if (ArrayModelPrimitives.hasOwnSlot(receiver, sourceIndex)) {
                result[index] = receiver[sourceIndex];
            }

            index++;
        }
        return result;
    }

    static concat(receiver: any[], first: any[], second: any[] | undefined): any[] {
        const firstOffset = receiver.length;
        const secondOffset = firstOffset + first.length;
        const length = second === undefined ? secondOffset : secondOffset + second.length;
        const result = ArrayModelPrimitives.allocateLike(receiver, length);

        ArrayModels.copyOwnSlots(receiver, result, 0);
        ArrayModels.copyOwnSlots(first, result, firstOffset);
        if (second !== undefined) {
            ArrayModels.copyOwnSlots(second, result, secondOffset);
        }

        return result;
    }

    private static copyOwnSlots(source: any[], result: any[], offset: number): void {
        ArrayModelPrimitives.prepareOwnSlots(source);
        const length = source.length;
        let index = 0;
        while (index < length) {
            if (ArrayModelPrimitives.hasOwnSlot(source, index)) {
                result[offset + index] = source[index];
            }

            index++;
        }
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
