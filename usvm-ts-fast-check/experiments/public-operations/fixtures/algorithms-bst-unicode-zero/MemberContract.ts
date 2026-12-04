import { BinarySearchTree } from './binary_search_tree';

export function isEmpty(codePoint: number): boolean {
    const tree = new BinarySearchTree<number>();
    const initialEmpty = tree.isEmpty();
    tree.insert(codePoint);
    return initialEmpty && !tree.isEmpty();
}

export function findMin(codePoint: number): boolean {
    const tree = new BinarySearchTree<number>();
    tree.insert(codePoint);
    tree.insert(codePoint + 1);
    tree.insert(codePoint - 1);
    return tree.findMin() === codePoint - 1;
}

export function findMax(codePoint: number): boolean {
    const tree = new BinarySearchTree<number>();
    tree.insert(codePoint);
    tree.insert(codePoint + 1);
    tree.insert(codePoint - 1);
    return tree.findMax() === codePoint + 1;
}

export function inOrderTraversal(codePoint: number): boolean {
    const tree = new BinarySearchTree<number>();
    tree.insert(codePoint);
    tree.insert(codePoint + 1);
    tree.insert(codePoint - 1);
    const result = tree.inOrderTraversal();
    return result.length === 3 && result[0] === codePoint - 1 && result[1] === codePoint && result[2] === codePoint + 1;
}
