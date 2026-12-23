type Order = (a: number, b: number) => number;

class Ascending {
    static compare(a: number, b: number): number {
        return a - b;
    }
}

class Descending {
    static compare(a: number, b: number): number {
        return b - a;
    }
}

class ComparatorWithInstanceField {
    compare = 42;

    static compare(a: number, b: number): number {
        return a - b;
    }
}

class OrderedPair {
    #compare: Order;

    constructor(compare: Order = Ascending.compare) {
        this.#compare = compare;
    }

    matches(compare: Order): boolean {
        return this.#compare === compare;
    }

    order(a: number, b: number): number {
        return this.#compare(a, b);
    }
}

class StaticMethodValues {
    static sameNameAsInstanceField(): number {
        const compare = ComparatorWithInstanceField.compare;
        return compare(2, 5);
    }

    static storeDefault(): boolean {
        const pair = new OrderedPair();
        return pair.matches(Ascending.compare) && !pair.matches(Descending.compare);
    }

    static callDefault(): number {
        const pair = new OrderedPair();
        return pair.order(2, 5);
    }

    static callExplicit(): number {
        const pair = new OrderedPair(Descending.compare);
        return pair.order(2, 5);
    }

    static distinctInstances(): number {
        const first = new OrderedPair();
        const second = new OrderedPair(Descending.compare);
        return first.order(2, 5) * 10 + second.order(2, 5);
    }

    static replaceMethod(): number {
        const original = new OrderedPair();
        Ascending.compare = Descending.compare;
        const updated = new OrderedPair();
        return original.order(2, 5) * 10 + updated.order(2, 5);
    }

    static invalidReplacement(): number {
        Ascending.compare = {} as Order;
        const pair = new OrderedPair();
        return pair.order(2, 5);
    }

    static invalidTarget(): number {
        const pair = new OrderedPair({} as Order);
        return pair.order(2, 5);
    }
}
