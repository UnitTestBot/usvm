import { evaluate } from "./subject";

export function holds(value: number): boolean {
    return evaluate(value) > 0;
}

export function failsForLongPath(value: number): boolean {
    return evaluate(value) < 100000;
}
