import offset from "./Cycle";

const total = offset + 1;
export default total + 1;

export class CycleReader {
    read(): number {
        return total;
    }
}
