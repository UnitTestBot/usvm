class Bias {
    readonly offset: number;

    constructor(offset: number) {
        this.offset = offset;
    }

    lexicalArrow(receiver: Bias): number {
        const arrow = (first: number, second: number): number => this.offset + first * 10 + second;
        return arrow.bind(receiver, 2)(3);
    }
}

class OwnBind {
    bind(offset: number): number {
        return offset + 200;
    }
}

function ordinary(this: Bias, first: number, second: number): number {
    return this.offset + first * 10 + second;
}

function nullReceiver(this: Bias | null, first: number, second: number): number {
    return (this === null ? 100 : this.offset) + first * 10 + second;
}

export class BindContract {
    static prefixAndThis(): number {
        const bound = ordinary.bind(new Bias(7), 2);
        return bound(3);
    }

    static secondBindKeepsReceiver(): number {
        return nullReceiver.bind(null, 2).bind(new Bias(7), 3)();
    }

    static lexicalThis(): number {
        return new Bias(11).lexicalArrow(new Bias(7));
    }

    static distinctIdentity(): boolean {
        const receiver = new Bias(7);
        const first = ordinary.bind(receiver, 1);
        const second = ordinary.bind(receiver, 1);
        return first !== second;
    }

    static userMethod(): number {
        return new OwnBind().bind(1);
    }
}
