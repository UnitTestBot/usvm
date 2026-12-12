import offset from "../Leaf";

const total = offset + offset;

export class LazyDefaults {
    read(): number {
        return total;
    }

    shadow(): number {
        const offset = 2;
        return total + offset;
    }
}
