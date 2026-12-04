import { DoublyLinkedList } from './Subject';

export function reverse(a: number, b: number, c: number): boolean {
    const list = new DoublyLinkedList<number>();
    const wasEmpty = list.reverse() === null;
    list.push(a);
    list.push(b);
    list.push(c);

    const result = list.reverse();
    const values = list.toArray();
    return wasEmpty && result === list && values.length === 3 && values[0] === a && values[1] === b && values[2] === c;
}

export function toArray(a: number, b: number, c: number): boolean {
    const list = new DoublyLinkedList<number>();
    const initiallyEmpty = list.toArray().length === 0;
    list.push(a);
    list.push(b);
    list.push(c);
    const values = list.toArray();
    return initiallyEmpty && values.length === 3 && values[0] === c && values[1] === b && values[2] === a;
}
