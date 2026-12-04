function receivesGlobalReceiver(): boolean {
    return this === globalThis;
}

class ArrayPredicateSloppy {
    static sloppyCallback(): boolean {
        const values = [1];

        return values.some(receivesGlobalReceiver);
    }

    static sloppyReduce(): boolean {
        return [3].reduce(receivesGlobalReceiver, false);
    }
}
