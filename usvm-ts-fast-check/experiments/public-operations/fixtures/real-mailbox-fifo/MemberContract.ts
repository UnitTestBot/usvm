import { Mailbox } from './Subject';

export function clear(values: number[]): boolean {
    const first = values[0] ?? 0;
    const second = first + 1;
    const third = first + 2;
    let seen = 0;
    let recordedFirst = 0;
    let recordedSecond = 0;
    const mailbox = new Mailbox<number>(value => {
        if (seen === 0) recordedFirst = value;
        if (seen === 1) recordedSecond = value;
        seen++;
    });

    mailbox.clear();
    mailbox.enqueue(first);
    mailbox.enqueue(second);
    mailbox.clear();
    mailbox.enqueue(third);
    mailbox.start();
    return seen === 2 && recordedFirst === first && recordedSecond === third;
}
