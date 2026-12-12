export class ObjectCopy {
    static copyAndOverwrite(): number {
        const shared = { n: 3 }
        const source = { keep: 4, shared, replaced: 17, absent: undefined, erased: 20 }
        delete source.erased
        const result = { prefix: 5, ...source, ...{ replaced: true }, keep: 7 }
        source.keep = 9
        shared.n = 6
        return result.shared === shared && result.shared.n === 6 && result.keep === 7 &&
            result.prefix === 5 && result.replaced === true && !("erased" in result) &&
            "absent" in result && result.absent === undefined ? 1 : 0
    }

    static order(): number {
        const first = { b: 1, "10": 7, "2": 8, a: 3 }
        const keys = Object.keys({ z: 0, ...first, ...{ b: 2, x: 5 } })
        return keys.length === 6 && keys[0] === "2" && keys[1] === "10" && keys[2] === "z" &&
            keys[3] === "b" && keys[4] === "a" && keys[5] === "x" ? 1 : 0
    }

    static rest(): number {
        const source = { a: 3, b: 4, c: true }
        const { a, ...others } = source
        return a === 3 && others.b === 4 && others.c && !("a" in others) ? 1 : 0
    }

    static ignorePrimitives(): number {
        const values: any[] = [null, undefined, 17, true]
        const copy = { a: 4, ...values[0], ...values[1], ...values[2], ...values[3] }
        return copy.a === 4 ? 1 : 0
    }

    static nullRestThrows(): number {
        const source: any = null
        try {
            const { ...rest } = source
            return 0
        } catch {
            return 1
        }
    }

    static restNull(): object {
        const source: any = null
        const { ...rest } = source
        return rest
    }

    static restUndefined(): object {
        const source: any = undefined
        const { ...rest } = source
        return rest
    }

    static sparseArrayAndString(): number {
        const arr = [10, 20, 30]
        delete arr[1]
        const copy = { ...arr }
        const chars = { ...("xy" as any) }
        return copy["0"] === 10 && !("1" in copy) && copy["2"] === 30 && !("length" in copy) &&
            chars["0"] === "x" && chars["1"] === "y" ? 1 : 0
    }

    static symbolic(n: number): number {
        const copy = { ...{ n } }
        return copy.n > 5 ? 11 : 22
    }

    static unsupportedSource(): number {
        const source = new WithMethod()
        const copy = { ...source }
        return copy.n
    }

    static unsupportedReinsertion(): number {
        const source = { a: 1, b: 2 }
        delete source.a
        source.a = 3
        const copy = { ...source }
        return copy.a
    }
}

class WithMethod {
    n = 7
    value(): number { return this.n }
}
