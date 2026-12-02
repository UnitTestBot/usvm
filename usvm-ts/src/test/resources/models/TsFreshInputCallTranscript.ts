export class TsFreshInputCallTranscript {
    static chooseTwice(adapter: any): number {
        const first = adapter.choose(11);
        if (first !== 7) return -1;

        const second = adapter.choose(first);
        return second === 5 ? 23 : -2;
    }
}
