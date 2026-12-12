export class BigIntLiteral {
    choose(useBigInt: boolean): boolean {
        if (useBigInt) {
            return 16n < 32n;
        }

        return false;
    }
}
