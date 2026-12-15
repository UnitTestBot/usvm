export class DeferredFresh {
    static stringDomain(text: string): number {
        if (text.charCodeAt(0) < 0) return -1;
        return 1;
    }

    static twoCalls(): number {
        let effects = 0;
        const first = Math.abs(++effects);
        const second = Math.abs(-3);
        if (first < 0) return -effects;
        return second * effects;
    }

    static arrayEffect(): number {
        const values = [1];
        values.push(2);
        if (values.length === 1) return 1;
        return 2;
    }

    static upstreamGap(value: number): number {
        if (value < value) return 3;
        const result = Number.isInteger(value);
        if (result) return 1;
        return 2;
    }
}
