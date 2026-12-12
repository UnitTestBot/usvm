import offset from "./Live";

const total = offset + 1;

export class LiveReader {
    read(): number {
        return total;
    }
}
