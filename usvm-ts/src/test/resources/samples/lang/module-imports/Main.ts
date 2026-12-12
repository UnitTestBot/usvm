import offset, { step as jump, cell as counter, slots } from "./Bindings";

const threshold = jump + offset;
counter.value = counter.value + 1;
slots[0] = slots[0] + 3;

export class ModuleImports {
    classify(value: number): number {
        if (value === threshold) {
            return 1;
        }
        return 0;
    }

    aliases(): number {
        return threshold * 100 + counter.value * 10 + slots[0];
    }
}
