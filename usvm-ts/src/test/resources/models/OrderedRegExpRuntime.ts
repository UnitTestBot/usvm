export class OrderedRegExpRuntime {
    static moveCaptures(): number {
        const regexp = /^(\d+)?('?)/;
        const prefixed = regexp.exec("12'R");
        const bare = "R".match(regexp);
        return prefixed?.[0] === "12'" && prefixed[1] === "12" && prefixed[2] === "'" &&
            bare?.[0] === "" && bare[1] === undefined && bare[2] === "" ? 1 : 0;
    }

    static findLeftmostAndFirst(): number {
        const shorter = "xaba".match(/a|ab/);
        const longer = /ab|a/.exec("xaba");
        return shorter?.[0] === "a" && shorter.index === 1 &&
            longer?.[0] === "ab" && longer.index === 1 ? 1 : 0;
    }

    static backtrackingPreservesCaptureOrder(): number {
        const greedy = /^(a*)a$/.exec("aaaa");
        const alternative = "ab".match(/^((ab)|a)(b)$/);
        return greedy?.[0] === "aaaa" && greedy[1] === "aaa" &&
            alternative?.[1] === "a" && alternative[2] === undefined && alternative[3] === "b" ? 1 : 0;
    }

    static whitespaceDotAndAbsoluteEnd(): number {
        const whitespace = /^\s+a$/.test("\uFEFF\u2028a");
        const nelIsNotWhitespace = !/^\s+a$/.test("\u0085a");
        const astral = /^(.)(.)$/.exec("\uD83D\uDE42");
        const rejectsLineBreak = /^a*$/.exec("aa\r\n") === null;
        const passesEmpty = /^a*$/.test("");
        return whitespace && nelIsNotWhitespace && astral?.[1] === "\uD83D" && astral[2] === "\uDE42" &&
            rejectsLineBreak && passesEmpty ? 1 : 0;
    }

    static nativeExecOnLinearPattern(): number {
        const output = /(ab)/.exec("zab");
        return output?.[1] === "ab" && output.index === 1 && output.input === "zab" ? 1 : 0;
    }

    static symbolic(input: string): boolean {
        if (/^(a*)ab$/.test(input)) return true;
        return false;
    }

    static plainTest(): boolean {
        if (/^(a*)ab$/.test("aaab")) return true;
        return false;
    }

    static overBudget(): boolean {
        return /^a*$/.test("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    }

    static flagsStayResidual(): boolean {
        return /a*/g.test("aaa");
    }
}
