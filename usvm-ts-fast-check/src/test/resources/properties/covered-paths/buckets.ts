export function bucket(value: number, priority: boolean): number {
    let index: number;
    if (value >= 0) {
        index = 1;
    } else {
        index = 2;
    }

    if (priority) {
        return index + 2;
    }
    return index;
}
