export class ForkBlackList {
    static route(early: boolean, target: boolean, tail: boolean): number {
        if (early) return 1;
        if (target) {
            if (tail) return 3;
            return 4;
        }
        return 2;
    }
}
