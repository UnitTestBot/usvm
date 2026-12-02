export class NativeBooleanCall {
    static convertsNumber(value: number): boolean {
        if (Boolean(value)) return true;
        return false;
    }

    static noArguments(): boolean {
        return Boolean() === false;
    }

    static evaluatesExtras(): boolean {
        let extra = 0;
        const result = Boolean(0, extra = 19);
        return !result && extra === 19;
    }

    static evaluatesFixedSpread(): boolean {
        let extra = 0;
        const result = Boolean(...[0, extra = 31]);
        return !result && extra === 31;
    }

    static respectsLocalBinding(): boolean {
        const Boolean = (value: number): number => value + 41;
        return Boolean(1) === 42;
    }
}
