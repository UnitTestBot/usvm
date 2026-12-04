import { Position } from "./src/vs/editor/common/core/position.js";

export function delta(lineA: number, columnA: number, lineB: number, columnB: number): boolean {
    const position = new Position(lineA, columnA);
    const result = position.delta(lineB - lineA, columnB - columnA);
    const expectedIdentity = lineA === lineB && columnA === columnB;
    return result.lineNumber === lineB && result.column === columnB &&
        (result === position) === expectedIdentity && position.lineNumber === lineA && position.column === columnA;
}

export function clone(lineA: number, columnA: number): boolean {
    const original = new Position(lineA, columnA);
    const copy = original.clone();
    return original !== copy && copy.lineNumber === lineA && copy.column === columnA;
}
