import { CircularQueue } from './Subject';

export function scenario(a: number, b: number, value: number, op0: number, op1: number, op2: number, op3: number) {
    const subject = new CircularQueue<number>(3);
    subject.enqueue(a);
    subject.enqueue(b);

    const model = [a, b, 0];
    const operations = [op0, op1, op2, op3];
    let modelSize = 2;
    let valid = true;

    for (let step = 0; step < 4; step++) {
        const operation = operations[step];
        if (operation === 0 && modelSize < 3) {
            subject.enqueue(value);
            model[modelSize] = value;
            modelSize++;
        } else if (operation === 1 && modelSize > 0) {
            const expected = model[0];
            const removed = subject.dequeue();
            if (removed !== expected) valid = false;
            for (let position = 0; position + 1 < modelSize; position++) model[position] = model[position + 1];
            modelSize--;
        } else if (operation === 2) {
            const expected = modelSize === 0 ? null : model[0];
            if (subject.peek() !== expected) valid = false;
        } else if (operation === 3) {
            for (let position = 0; position < modelSize; position++) {
                if (subject.dequeue() !== model[position]) valid = false;
            }
            modelSize = 0;
        }

        if (subject.length() !== modelSize) valid = false;
        if (subject.isEmpty() !== (modelSize === 0)) valid = false;
        const expectedFront = modelSize === 0 ? null : model[0];
        if (subject.peek() !== expectedFront) valid = false;
    }

    return {valid, length: subject.length(), expectedLength: modelSize};
}

export function check(a: number, b: number, value: number, op0: number, op1: number, op2: number, op3: number): boolean {
    return scenario(a, b, value, op0, op1, op2, op3).valid;
}
