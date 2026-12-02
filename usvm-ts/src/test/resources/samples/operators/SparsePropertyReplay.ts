class SparsePropertyReplay {
    inspect(left: unknown[], right: unknown[]) {
        return left === right && left.length === 3 && !(0 in left) && (1 in left) && left[1] === undefined && !(2 in left);
    }

    distinct() {
        return [[], []];
    }

    hidden() {
        const result = new Array(1);
        Object.defineProperty(result, 0, { value: undefined, enumerable: false });
        return result;
    }

    empty() {
        return [];
    }
}
