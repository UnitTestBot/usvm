function receivesGlobalReceiver(): boolean {
    return this === globalThis;
}

class ArrayPredicateSloppy {
    static sloppyCallback(): boolean {
        const values = [1];

        return values.some(receivesGlobalReceiver);
    }
}
