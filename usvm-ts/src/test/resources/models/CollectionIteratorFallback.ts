export class CollectionIteratorFallback {
    static inputMap(map: Map<number, number>): number {
        map.clear();
        map.set(1, 7);

        for (const entry of map) {
            return map.size;
        }
        return -1;
    }

    static localSet(): number {
        const set = new Set<number>();
        set.add(7);

        for (const value of set) {
            return set.size;
        }
        return -1;
    }
}
