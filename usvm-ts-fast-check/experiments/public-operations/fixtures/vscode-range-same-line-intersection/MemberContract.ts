import { Range } from "./src/vs/editor/common/core/range.js";
import { Position } from "./src/vs/editor/common/core/position.js";

export function plusRange(lineA: number, columnA: number, lengthA: number, lineB: number, columnB: number, lengthB: number): boolean {
    const endA = columnA + lengthA;
    const endB = columnB + lengthB;
    const a = new Range(lineA, columnA, lineA, endA);
    const b = new Range(lineB, columnB, lineB, endB);
    const hull = a.plusRange(b);

    const radix = 4096;
    const aStartsFirst = lineA * radix + columnA <= lineB * radix + columnB;
    const aEndsLast = lineA * radix + endA >= lineB * radix + endB;
    return hull.startLineNumber === (aStartsFirst ? lineA : lineB) &&
        hull.startColumn === (aStartsFirst ? columnA : columnB) &&
        hull.endLineNumber === (aEndsLast ? lineA : lineB) &&
        hull.endColumn === (aEndsLast ? endA : endB);
}

export function containsPosition(lineA: number, columnA: number, lengthA: number, lineB: number, columnB: number): boolean {
    const endColumn = columnA + lengthA;
    const range = new Range(lineA, columnA, lineA, endColumn);
    const point = new Position(lineB, columnB);
    const expected = lineB === lineA && columnA <= columnB && columnB <= endColumn;
    return range.containsPosition(point) === expected;
}

export function collapseToEnd(lineA: number, columnA: number, lengthA: number): boolean {
    const endColumn = columnA + lengthA;
    const range = new Range(lineA, columnA, lineA, endColumn);
    const collapsed = range.collapseToEnd();
    return collapsed.startLineNumber === lineA && collapsed.endLineNumber === lineA &&
        collapsed.startColumn === endColumn && collapsed.endColumn === endColumn;
}
