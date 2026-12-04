import FlatQueue from './Subject';

export function scenario(a: number, b: number, c: number) {
    const subject = new FlatQueue();
    subject.push(a, a); subject.push(b, b); subject.push(c, c);
    const first = subject.pop(); const second = subject.pop(); const third = subject.pop();
    let low = a, middle = b, high = c;
    if (low > middle) { const temporary = low; low = middle; middle = temporary; }
    if (middle > high) { const temporary = middle; middle = high; high = temporary; }
    if (low > middle) { const temporary = low; low = middle; middle = temporary; }
    return {first, second, third, low, middle, high, count: subject.length};
}

export function check(a: number, b: number, c: number): boolean {
    const o = scenario(a, b, c);
    return o.first === o.low && o.second === o.middle && o.third === o.high && o.count === 0;
}
