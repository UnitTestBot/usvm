export class RuntimeLimitationBoundaries {
    static forwardExecutor(): boolean {
        return RuntimeLimitationBoundaries.constructPromise((resolve) => resolve(7)) !== undefined;
    }

    private static constructPromise(executor: (resolve: (value: number) => void) => void): Promise<number> {
        return new Promise<number>(executor);
    }

    static assignStringLength(): number {
        const array = [7, 11];
        const length: any = "1";
        array.length = length;
        return array.length;
    }

    static deleteLength(): boolean {
        const array = [7, 11];
        // @ts-expect-error A required property cannot be deleted.
        return delete array.length;
    }

    static oversizedArray(): number {
        return new Array<number>(1000000).length;
    }

    static arrayFromLength(length: number): number {
        return new Array<number>(length).length;
    }

    static infeasibleArrayCapacityBranch(length: number): number {
        if (length !== 2) return 7;
        return new Array<number>(length + 1).length;
    }

    static regularExpressionLiteral(): boolean {
        return /value|other/.test("value");
    }

    static unsupportedConversionOrSupportedSibling(flag: boolean, value: { field: number }): string {
        if (flag) return "supported";
        return "prefix" + value;
    }

    static ordinaryNumericKeyField(): number {
        const value = { 0: 17 };
        return value[0];
    }

    static ordinaryLengthField(): number {
        const record = { length: 17 };
        return record.length;
    }

    static unsupportedNumericConversionOrSupportedSibling(useObject: boolean): number {
        const values: unknown[] = [7];
        if (useObject) values[0] = { value: 42 };

        return +values[0];
    }

    static modeledNumericConversions(): boolean {
        const values: unknown[] = [true, false, 7, null, undefined];

        return +values[0] === 1
            && +values[1] === 0
            && +values[2] === 7
            && +values[3] === 0
            && Number.isNaN(+values[4])
            && +"" === 0
            && +"7" === 7
            && +" " === 0
            && Number.isNaN(+"x");
    }

    static unsupportedNumericBinaryConversionOrSupportedSibling(useObject: boolean): number {
        const values: unknown[] = [7];
        if (useObject) values[0] = { value: 42 };

        return values[0] - 1;
    }

    static dynamicStringAdditionOrSupportedNumericSibling(useString: boolean): number {
        const values: any[] = [7];
        if (useString) values[0] = "1";

        return values[0] + 2;
    }
}
