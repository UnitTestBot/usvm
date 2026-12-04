import { BinarySearchTree } from "./binary_search_tree";

const ZERO_CODE_POINTS = [0x660, 0x30, 0x966, 0xE50, 0x1D7CE];

export function property(codePoint: number): boolean {
    const tree = new BinarySearchTree<number>();
    for (let index = 0; index < ZERO_CODE_POINTS.length; index++) {
        tree.insert(ZERO_CODE_POINTS[index]);
    }

    let expected = false;
    for (let index = 0; index < ZERO_CODE_POINTS.length; index++) {
        expected = expected || codePoint === ZERO_CODE_POINTS[index];
    }

    return tree.has(codePoint) === expected;
}

export function checkResult(result: boolean): boolean {
    return result;
}
