// The test supplies the external call signatures at the EtsIR boundary.
// Keep all allocations, field stores, reads, calls and control flow in TypeScript.
class ExternalDependency {
    static verified(left: any, right: any, compare?: any): any { throw "external"; }
    static changed(left: any, right: any): any { throw "external"; }
    static renamed(left: any, right: any): any { throw "external"; }
}

class CommonJsCalls {
    symbolic(low: number, other: number): number {
        const records = [{ low: low, high: 10, data: "same" }];
        const record = { data: "same", high: 10, low: other };
        if (ExternalDependency.verified(records[0], record)) return 1;
        return 0;
    }

    distinctData(): number {
        const left = { low: 2, high: 4, data: "first" };
        const right = { low: 2, high: 4, data: "second" };
        return ExternalDependency.verified(left, right) ? 0 : 1;
    }

    keys(): number {
        if (!ExternalDependency.verified({}, {})) return 0;
        if (ExternalDependency.verified({}, { x: undefined })) return 0;
        if (ExternalDependency.verified({ x: 1 }, { y: 1 })) return 0;
        if (ExternalDependency.verified({ hasOwnProperty: 0 }, { hasOwnProperty: 1 })) return 0;
        return ExternalDependency.verified({ hasOwnProperty: false }, { hasOwnProperty: false }) ? 1 : 0;
    }

    strictEquality(): number {
        const same = { value: NaN };
        if (!ExternalDependency.verified(same, same)) return 0;
        if (ExternalDependency.verified(same, { value: NaN })) return 0;
        if (ExternalDependency.verified({ value: 0 }, { value: false })) return 0;
        return ExternalDependency.verified({ value: -0 }, { value: 0 }) ? 1 : 0;
    }

    mutation(): number {
        const left = { data: "first" };
        left.data = "second";
        return ExternalDependency.verified(left, { data: "second" }) ? 1 : 0;
    }

    nestedReferences(): number {
        const child = { id: 1 };
        if (ExternalDependency.verified({ x: child }, { x: { id: 1 } })) return 0;
        return ExternalDependency.verified({ x: child }, { x: child }) ? 1 : 0;
    }

    comparator(): number {
        return ExternalDependency.verified({}, {}, () => false) ? 1 : 0;
    }

    changed(): number {
        return ExternalDependency.changed({}, {}) ? 1 : 0;
    }

    renamed(): number {
        return ExternalDependency.renamed({}, {}) ? 1 : 0;
    }

    array(): number {
        return ExternalDependency.verified([1], [1]) ? 1 : 0;
    }

    dynamic(): number {
        const record: any = {};
        record.extra = 1;
        return ExternalDependency.verified(record, {}) ? 1 : 0;
    }

    deleted(): number {
        const record = { x: 1 };
        delete record.x;
        return ExternalDependency.verified(record, {}) ? 1 : 0;
    }

    prototype(): number {
        const record: any = {};
        record.__proto__ = { x: 1 };
        return ExternalDependency.verified(record, {}) ? 1 : 0;
    }

    getter(): number {
        const record = { get x() { return 1; } };
        return ExternalDependency.verified(record, {}) ? 1 : 0;
    }
}
