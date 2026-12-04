import CircularLinkedList from "./src/06-linked-list/circular-linked-list";

const ZERO_CODE_POINTS = [0x660, 0x30, 0x966, 0xE50, 0x1D7CE];

export function property(codePoint: number): boolean {
    const list = new CircularLinkedList<number>();
    for (let index = 0; index < ZERO_CODE_POINTS.length; index++) {
        list.append(ZERO_CODE_POINTS[index]);
    }

    const removed = list.remove(codePoint);
    let expectedRemoved: number | null = null;
    let remaining = 0;
    let positionsMatch = true;
    for (let index = 0; index < ZERO_CODE_POINTS.length; index++) {
        const entry = ZERO_CODE_POINTS[index];
        const position = list.indexOf(entry);
        if (entry === codePoint) {
            expectedRemoved = entry;
            positionsMatch = positionsMatch && position === -1;
        } else {
            positionsMatch = positionsMatch && position === remaining;
            remaining++;
        }
    }

    return removed === expectedRemoved && list.getSize() === remaining && positionsMatch;
}

export function checkResult(result: boolean): boolean {
    return result;
}
