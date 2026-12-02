export class CounterInput {
    value: number;

    constructor(value: number) {
        this.value = value;
    }
}

export class CapturedInputFactory {
    static create(input: CounterInput): (direction: number) => number {
        let current = input.value;

        return (direction: number) => {
            current = current + (direction === -1 ? -1 : 1);
            return current;
        };
    }

    static observe(): number[] {
        const input = new CounterInput(21);
        const next = CapturedInputFactory.create(input);

        const first = next(1);
        const second = next(-1);

        return [first, second, input.value];
    }
}

export class PrimitiveCaptureFactory {
    static create(expected: number): (value: number) => number {
        return (value: number) => value === expected ? 1 : 0;
    }
}
