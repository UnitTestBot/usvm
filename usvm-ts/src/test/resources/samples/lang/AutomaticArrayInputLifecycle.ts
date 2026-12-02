class AutomaticArrayInputLifecycle {
    private last = -1;

    static classify(values: number[]): number {
        const seen = { count: 0, positive: false };
        values.forEach((value) => {
            seen.count++;
            seen.positive = value > 0;
        });
        if (seen.count !== 1) return -1;
        return seen.positive ? 1 : 0;
    }

    record(values: number[]): number {
        const result = { value: -1 };
        values.forEach((value) => { result.value = value > 0 ? 11 : 17; });
        this.last = result.value;
        return this.last;
    }

    report(): number {
        return this.last;
    }
}
