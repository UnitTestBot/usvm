import { measured } from "./target";

export function property(value: number): boolean {
    return measured(value) > 0;
}
