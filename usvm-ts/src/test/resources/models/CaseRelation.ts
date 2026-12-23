export class CaseRelation {
    static upper(s: string): number {
        const mapped = s.toUpperCase();
        if (s === "") return mapped === "" ? 0 : -1;
        if (s === "a") return mapped === "A" ? 1 : -1;
        if (s === "µ") return mapped === "Μ" ? 2 : -1;
        if (s === "ß") return mapped === "SS" ? 3 : -1;
        return -1;
    }

    static lower(s: string): number {
        const mapped = s.toLowerCase();
        if (s === "") return mapped === "" ? 0 : -1;
        if (s === "a") return mapped === "a" ? 1 : -1;
        if (s === "µ") return mapped === "µ" ? 2 : -1;
        if (s === "ß") return mapped === "ß" ? 3 : -1;
        return -1;
    }
}
