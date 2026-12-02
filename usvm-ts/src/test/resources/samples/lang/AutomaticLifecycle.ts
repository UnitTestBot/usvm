class AutomaticLifecycle {
    private total: number;

    constructor() {
        this.total = 11;
    }

    static factory() {
        const captured = 41;
        return function(this: undefined): number {
            return this === undefined ? captured : -1;
        };
    }

    static maybeFactory(flag: boolean): (() => number) | undefined {
        if (flag) return () => 9;
        return undefined;
    }

    private static privateFactory() {
        return () => 7;
    }

    field = function(this: AutomaticLifecycle): number {
        return this.total;
    };

    optional: (() => number) | undefined = undefined;

    increase(): void {
        this.total = this.total + 2;
    }

    read(): number {
        return this.total;
    }
}
