export function evaluate(value: number): number {
    let count = 1;
    switch (value) {
        case 42:
            count = 100000;
            break;
        default:
            break;
    }

    let sum = 0;
    for (let i = 0; i < count; i++) {
        sum += 1;
    }
    return sum;
}
