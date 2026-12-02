function createReader(value: number) {
    return {
        value,
        read(): number {
            if (this === undefined) return -1;

            return this.value;
        },
    };
}

export class ObjectLiteralMethods {
    identity(): boolean {
        const first = createReader(3);
        const second = createReader(3);
        const read = first.read;

        return read === first.read && read !== second.read;
    }

    receiver(): number {
        const original = createReader(3);
        const borrowed = { value: 9, read: original.read };
        const detached = original.read;

        return original.read() * 100 + borrowed.read() * 10 + detached();
    }

    replacingAnOwnMethod(): number {
        const subject = { read() { return 5; } };
        const old = subject.read;
        subject.read = () => 8;

        return old() * 10 + subject.read();
    }

    sharedCapture(): number {
        let value = 1;
        const subject = {
            increase() { value += 2; },
            read() { return value; },
        };
        const arrow = () => value;
        value = 5;
        subject.increase();

        return 100 * subject.read() + 10 * arrow() + value;
    }

    propertyOrder(): number {
        const effects = { trace: 1 };
        const subject = {
            before: (effects.trace = effects.trace * 10 + 2),
            read() {
                effects.trace = effects.trace * 10 + 5;
                return effects.trace;
            },
            after: (effects.trace = effects.trace * 10 + 3),
        };
        effects.trace = effects.trace * 10 + 4;

        return subject.read();
    }

    computedKeyOrder(): number {
        const effects = { trace: 1 };
        const key = (): "read" => {
            effects.trace = effects.trace * 10 + 3;
            return "read";
        };
        const subject = {
            before: (effects.trace = effects.trace * 10 + 2),
            [key()]() {
                effects.trace = effects.trace * 10 + 6;
                return effects.trace;
            },
            after: (effects.trace = effects.trace * 10 + 4),
        };
        effects.trace = effects.trace * 10 + 5;

        return subject.read();
    }

    spreadOrder(): number {
        const effects = { trace: 0 };
        const spread = () => {
            effects.trace = effects.trace * 10 + 2;
            return { read: () => 7 };
        };
        const subject = {
            first: (effects.trace = effects.trace * 10 + 1),
            read() { return 1; },
            ...spread(),
            last: (effects.trace = effects.trace * 10 + 3),
        };

        return effects.trace * 10 + subject.read();
    }

    accessor(): number {
        const subject = {
            value() { return 4; },
            get read() { return this.value(); },
        };

        return subject.read;
    }

    asyncDeclaration(): boolean {
        const effects = { calls: 0 };
        const subject = {
            async read(): Promise<number> {
                effects.calls += 1;
                throw 47;
            },
        };
        const stored = subject.read;

        return effects.calls === 0 && stored === subject.read;
    }

    asyncInvocation(): number {
        const effects = { calls: 0 };
        const subject = {
            async read(): Promise<number> {
                effects.calls += 1;
                return 23;
            },
        };
        const pending = subject.read();

        return typeof pending === "object" ? effects.calls : -1;
    }

    notConstructable(): never {
        const subject = {
            read() { throw 47; },
        };
        const ctor: any = subject.read;

        new ctor();
        throw 91;
    }
}
