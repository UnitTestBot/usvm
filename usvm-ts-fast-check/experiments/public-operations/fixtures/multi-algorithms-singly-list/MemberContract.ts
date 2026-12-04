import { SinglyLinkedList } from './Subject';


export function toArray(a: number, b: number, c: number): boolean {
    const list = new SinglyLinkedList<number>();
    const initiallyEmpty = list.toArray().length === 0;
    list.push(a);
    list.push(b);
    list.push(c);
    const values = list.toArray();
    return initiallyEmpty && values.length === 3 && values[0] === c && values[1] === b && values[2] === a;
}
