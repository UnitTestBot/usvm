class Atom {
    constructor(readonly value: "atom", scale?: number) {}
}

class RestChoice {
    readonly marker: string;

    constructor(...arguments_: [Atom] | [string, number]) {
        const first = arguments_[0];
        this.marker = typeof first === "string" ? first : first.value;
    }
}

class TextChoice {
    constructor(readonly value: string) {}
}

class PrivateConstructor {
    private constructor() {}
}

abstract class AbstractValue {}

interface InterfaceValue {
    value: number;
}

class CyclicArgument {
    constructor(readonly next: CyclicArgument) {}
}

export class LifecycleInputPlanning {
    constructed(value: RestChoice): string {
        return value.marker;
    }

    privateConstructor(value: PrivateConstructor): void {}
    abstractClass(value: AbstractValue): void {}
    interfaceValue(value: InterfaceValue): void {}
    cycle(value: CyclicArgument): void {}

    classValue(value: typeof Atom): string {
        return new value("atom").value;
    }

    identity(callback: (value: number) => number): number {
        return callback(37);
    }

    noOp(callback: (value: number) => void): boolean {
        return callback(14) === undefined;
    }

    private predicate(callback: (value: number) => boolean): boolean {
        return callback(7);
    }

    unsupportedReturn(callback: (value: number) => CyclicArgument): void {}

    private stringSeed(choice: TextChoice): boolean {
        return choice.value === "branch";
    }

    private fixedLiteral(choice: Atom): boolean {
        return "other" === choice.value;
    }

    private unrelatedSeed(choice: TextChoice, other: string): boolean {
        return other === "unrelated";
    }
}

type NullableDecision = null | boolean;

export class NullablePredicateFactory {
    static filter(predicate: (value: number | null) => boolean | null): () => boolean {
        return () => predicate(null) === false;
    }

    static filterAlias(predicate: (value: number | null) => NullableDecision): () => boolean {
        return () => predicate(7) === false;
    }

    static opaque(predicate: (value: number | null) => CyclicArgument | AbstractValue): () => boolean {
        return () => predicate(null) !== undefined;
    }
}
