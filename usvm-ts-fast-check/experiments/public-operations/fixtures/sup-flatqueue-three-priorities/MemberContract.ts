import FlatQueue from "./Subject";

export function clear(a: number, b: number, c: number): boolean {
    const queue = new FlatQueue();
    queue.push(a, b);
    queue.push(b, c);
    queue.clear();

    const cleared = queue.length === 0 && queue.pop() === undefined;
    queue.push(c, a);
    const popped = queue.pop();
    return cleared && popped === c && queue.length === 0;
}

export function peek(a: number, b: number, c: number): boolean {
    const queue = new FlatQueue();
    const empty = queue.peek() === undefined;
    queue.push(a, b);
    queue.push(a + 1, c);

    const top = queue.peek();
    const topIsMinimum = (b <= c && top === a) || (c <= b && top === a + 1);
    return empty && topIsMinimum && queue.length === 2 && queue.pop() === top && queue.length === 1;
}

export function peekValue(a: number, b: number, c: number): boolean {
    const queue = new FlatQueue();
    const empty = queue.peekValue() === undefined;
    queue.push(a, b);
    queue.push(a + 1, c);

    const top = queue.peekValue();
    const minimumPriority = b <= c ? b : c;
    return empty && top === minimumPriority && queue.length === 2;
}
