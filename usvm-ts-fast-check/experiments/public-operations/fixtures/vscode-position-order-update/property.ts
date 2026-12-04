import { Position } from "./src/vs/editor/common/core/position.js";

export function property(lineA: number, columnA: number, lineB: number, columnB: number): boolean {
    const a = new Position(lineA, columnA);
    const b = new Position(lineB, columnB);
    const rankA = 160 * (lineA - 1) + columnA;
    const rankB = 160 * (lineB - 1) + columnB;
    const compare = Position.compare(a, b);
    const revised = a.with(b.lineNumber, b.column);

    return a.isBefore(b) === (rankA < rankB) &&
        a.isBeforeOrEqual(b) === (rankA <= rankB) &&
        (compare === 0) === (rankA === rankB) &&
        (compare < 0) === (rankA < rankB) &&
        (compare > 0) === (rankA > rankB) &&
        revised.lineNumber === lineB && revised.column === columnB &&
        a.lineNumber === lineA && a.column === columnA &&
        (revised === a) === (rankA === rankB);
}
