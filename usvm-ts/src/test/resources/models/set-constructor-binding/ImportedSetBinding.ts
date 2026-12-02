import { Set } from "./LocalSetBinding.ts";

export class ImportedSetBinding {
    static importedSize(): number {
        return new Set().size;
    }
}
