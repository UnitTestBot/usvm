export class Set {
    readonly size: number;

    constructor(size: number = 47) {
        this.size = size;
    }
}

export class LocalSetBinding {
    static localSize(): number {
        return new Set(31).size;
    }
}
