import List from './src/06-linked-list/circular-linked-list';

export function prepend(codePoint: number): boolean {
    const list = new List<number>();
    list.append(codePoint);
    list.prepend(codePoint + 1);
    return list.getSize() === 2 && list.removeAt(0) === codePoint + 1 && list.removeAt(0) === codePoint;
}

export function clear(codePoint: number): boolean {
    const list = new List<number>();
    list.append(codePoint);
    list.append(codePoint + 1);
    list.clear();
    const empty = list.isEmpty();
    list.append(codePoint + 2);
    return empty && list.getSize() === 1 && list.removeAt(0) === codePoint + 2;
}

export function insert(codePoint: number): boolean {
    const list = new List<number>();
    list.append(codePoint);
    list.append(codePoint + 2);
    const added = list.insert(1, codePoint + 1);
    return added && list.getSize() === 3 && list.removeAt(1) === codePoint + 1 && list.getSize() === 2;
}

export function reverse(codePoint: number): boolean {
    const list = new List<number>();
    list.append(codePoint);
    list.append(codePoint + 1);
    list.reverse();
    const first = list.getHead();
    if (first === null || first.next === null || first.next.next === null) return false;
    return first.element === codePoint + 1 && first.next.element === codePoint && first.next.next === first;
}
