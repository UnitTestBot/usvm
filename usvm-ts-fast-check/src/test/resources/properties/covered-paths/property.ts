import { evaluate } from "./subject";

export function resultIsNonzero(value: number): boolean {
    return evaluate(value) !== 0;
}

export function checkWithBranch(value: number): boolean {
    const result = evaluate(value);
    if (result === 0) {
        return false;
    }
    return true;
}

export function nonzeroInput(value: number): boolean {
    return value !== 0;
}
