import { Range } from "./src/vs/editor/common/core/range.js";

export function property(lineA: number, columnA: number, lengthA: number, lineB: number, columnB: number, lengthB: number): boolean {
    const a = new Range(lineA, columnA, lineA, columnA + lengthA);
    const b = new Range(lineB, columnB, lineB, columnB + lengthB);
    const intersection = a.intersectRanges(b);

    const disjoint = lineA !== lineB || columnA + lengthA < columnB || columnB + lengthB < columnA;
    if (disjoint) {
        return intersection === null;
    }
    if (intersection === null) {
        return false;
    }

    const start = intersection.startColumn;
    const end = intersection.endColumn;
    return intersection.startLineNumber === lineA && intersection.endLineNumber === lineA &&
        start >= columnA && start >= columnB && end <= columnA + lengthA && end <= columnB + lengthB &&
        (start === columnA || start === columnB) && (end === columnA + lengthA || end === columnB + lengthB);
}
