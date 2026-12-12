import offset from "./Barrel";

const total = offset + 1;

export class BarrelReader {
    read(): number {
        return total;
    }
}
