enum Kind {
    Empty,
    Text = 5,
    Flag = 26,
}

enum Label {
    Text = "text",
    Flag = "flag",
}

class Tagged {
    constructor(public type: Kind) {}
}

class Named {
    constructor(public type: Label) {}
}

class Token {
    constructor(public id: number) {}
}

class Wrapped {
    constructor(public type: Token) {}
}

class EnumFieldStorage {
    static read(): number {
        const item = new Tagged(Kind.Text);
        return item.type;
    }

    static replace(flag: boolean): number {
        const first = new Tagged(Kind.Empty);
        const second = new Tagged(Kind.Text);
        if (flag) first.type = Kind.Flag;
        return first.type * 10 + second.type;
    }

    static indirect(): number {
        const item: any = new Tagged(Kind.Flag);
        item.type = Kind.Text;
        return item.type;
    }

    static readOtherFields(): boolean {
        const named = new Named(Label.Text);
        const wrapped = new Wrapped(new Token(17));
        return named.type === "text" && wrapped.type.id === 17;
    }

    static incompatibleEnumWrite(write: boolean): number {
        const item = new Tagged(Kind.Text);
        const wrong: any = false;
        if (write) item.type = wrong;
        return item.type;
    }

    static incompatibleObjectWrite(write: boolean): number {
        const item = new Wrapped(new Token(17));
        const wrong: any = 5;
        if (write) item.type = wrong;
        return 0;
    }
}
