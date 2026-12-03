class CallTargets {
    choose(): number {
        return 1;
    }

    static choose(): number {
        return 2;
    }
}

export function callBoth(): number {
    const instance = new CallTargets();
    const fromInstance = instance.choose();
    const fromClass = CallTargets.choose();
    return fromInstance + fromClass;
}
