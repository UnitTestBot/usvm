export function measured(value: number): number {
    let iterations = 1;
    if (value === 0) {
        iterations = 100000;
    }

    let sum = 0;
    for (let index = 0; index < iterations; index++) {
        sum += 1;
    }
    return sum;
}
