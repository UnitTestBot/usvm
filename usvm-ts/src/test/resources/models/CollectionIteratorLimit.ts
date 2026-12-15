export class CollectionIteratorLimit {
    static live(): number {
        const map = new Map<number, number>();
        map.set(3, 17);
        map.set(7, 25);
        const it = map.values();
        const first = it.next();
        const second = it.next();
        const third = it.next();
        const other = map.values().next();

        if (map.size !== 2 || map.get(7) !== 25 || !third.done) return -1;
        if (first.done && other.done && second.done) return 0;
        if (first.value !== 17 || other.value !== 17) return -2;
        if (second.done) return 1;
        return second.value === 25 ? 2 : -3;
    }

    static implicit(): number {
        const set = new Set<number>();
        set.add(11);
        set.add(19);
        let sum = 0;
        for (const value of set) {
            sum += value;
        }

        return sum;
    }
}
