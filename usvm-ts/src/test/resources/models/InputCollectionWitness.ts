export class InputCollectionWitness {
    sizeOnly(map: Map<number, number>): number {
        if (map.size === 0) return 0;
        if (map.size === 1) return 1;
        return 2;
    }

    overwrite(map: Map<number, number>): number {
        const before = map.size;
        map.clear();
        map.set(7, 11);
        map.set(8, 13);
        map.delete(7);
        map.set(7, 17);

        if (before === 0) return 0;
        if (before === 1) return 1;
        return 2;
    }

    overwriteKnown(map: Map<number, number>): number {
        if (map.get(7) !== 19) return 0;
        map.set(7, 23);
        return 1;
    }

    replaceSet(set: Set<number>): number {
        const before = set.size;
        set.clear();
        set.add(-0);
        set.add(NaN);
        set.add(0);

        if (before === 0) return 0;
        if (before === 1) return 1;
        return 2;
    }

    aliases(left: Map<number, number>, right: Map<number, number>): number {
        left.clear();
        right.clear();
        left.set(5, 17);
        return left === right ? 1 : 0;
    }

    ownProperty(map: Map<number, number>): Map<number, number> {
        map.set(2, 3);
        (map as any).tag = 7;
        return map;
    }

    cycle(map: Map<any, any>): Map<any, any> {
        map.set(map, map);
        return map;
    }
}

export class StaticCollectionWitness {
    static items = new Map<number, number>();

    static update(): number {
        const before = StaticCollectionWitness.items.size;
        StaticCollectionWitness.items.set(5, 17);
        return before;
    }
}
