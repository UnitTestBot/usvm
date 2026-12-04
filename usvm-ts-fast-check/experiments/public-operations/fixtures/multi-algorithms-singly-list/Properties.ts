import { SinglyLinkedList } from './Subject';

export function scenario(a: number, b: number, c: number, op0: number, op1: number, op2: number, index: number, value: number) {
    const subject = new SinglyLinkedList<number>();
    subject.append(a);
    subject.append(b);
    subject.append(c);

    const model = [a, b, c, 0, 0, 0];
    const operations = [op0, op1, op2];
    let modelSize = 3;
    let valid = true;

    for (let step = 0; step < 3; step++) {
        const operation = operations[step];
        if (operation === 0) {
            subject.append(value);
            model[modelSize] = value;
            modelSize++;
        } else if (operation === 1) {
            subject.push(value);
            for (let position = modelSize; position > 0; position--) model[position] = model[position - 1];
            model[0] = value;
            modelSize++;
        } else if (operation === 2 && index < modelSize) {
            const expected = model[index];
            const removed = subject.removeAt(index);
            if (removed !== expected) valid = false;
            for (let position = index; position + 1 < modelSize; position++) model[position] = model[position + 1];
            modelSize--;
        } else if (operation === 3 && modelSize > 0) {
            const expected = model[0];
            const removed = subject.pop();
            if (removed !== expected) valid = false;
            for (let position = 0; position + 1 < modelSize; position++) model[position] = model[position + 1];
            modelSize--;
        } else if (operation === 4 && modelSize > 0) {
            const expected = model[modelSize - 1];
            const removed = subject.removeTail();
            if (removed !== expected) valid = false;
            modelSize--;
        } else if (operation === 5) {
            subject.clear();
            modelSize = 0;
        } else if (operation === 6 && index <= modelSize) {
            subject.insertAt(index, value);
            for (let position = modelSize; position > index; position--) model[position] = model[position - 1];
            model[index] = value;
            modelSize++;
        }

        if (subject.getLength() !== modelSize) valid = false;
        if (subject.isEmpty() !== (modelSize === 0)) valid = false;
        if (subject.get(-1) !== null || subject.get(modelSize) !== null) valid = false;
        for (let position = 0; position < modelSize; position++) {
            if (subject.get(position) !== model[position]) valid = false;
        }
    }

    return {valid, length: subject.getLength(), expectedLength: modelSize};
}

export function check(a: number, b: number, c: number, op0: number, op1: number, op2: number, index: number, value: number): boolean {
    return scenario(a, b, c, op0, op1, op2, index, value).valid;
}
