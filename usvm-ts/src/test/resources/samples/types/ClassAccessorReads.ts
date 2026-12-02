class Counter {
    private count: number;

    constructor(initialCount: number) {
        this.count = initialCount;
    }

    get next(): number {
        this.count += 1;
        return this.count;
    }

    get failing(): number {
        throw 47;
    }

    ordinary(): number {
        return this.count;
    }
}

class InheritedCounter extends Counter {}

class OwnCounter extends Counter {
    // @ts-expect-error An own data property can shadow an inherited accessor at runtime.
    next = 17;
}

class SetterOnly {
    set value(next: number) {}
}

class GenericInput<T> {
    value: T;
}

class MiddleInput<U> extends GenericInput<U> {}

class NumericInput extends MiddleInput<number> {}

export class ClassAccessorReads {
    inheritedInputField(input: NumericInput): number {
        return input.value > 0 ? 1 : 0;
    }

    inheritedReads(): number {
        const counter = new InheritedCounter(4);
        const first = counter.next;
        const second = counter.next;

        return first * 10 + second;
    }

    ownDataShadow(): number {
        const counter = new OwnCounter(4);

        return counter.next;
    }

    getterException(): number {
        const counter = new InheritedCounter(4);

        try {
            return counter.failing;
        } catch (error) {
            return error === 47 ? 47 : 0;
        }
    }

    setterOnlyRead(): boolean {
        const object = new SetterOnly();

        return object.value === undefined;
    }

    ordinaryCall(): number {
        const counter = new InheritedCounter(4);

        return counter.ordinary();
    }

    unsupportedAccessorWrite(): number {
        const counter = new InheritedCounter(4);
        // @ts-expect-error The runtime assignment requires accessor semantics.
        counter.next = 10;

        return counter.next;
    }

    unsupportedPrototypeMutation(): number {
        const counter = new InheritedCounter(4);
        // @ts-expect-error The inherited legacy setter is not declared on this type.
        counter.__proto__ = null;

        return counter.next;
    }

    symbolicInput(counter: InheritedCounter): number {
        return counter.next;
    }
}
