import { realpathSync } from 'node:fs';
import type { Profiler } from 'node:inspector';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const MAX_SCRIPTS = 512;
const MAX_URL_CHARS = 8192;
const MAX_INTERVALS = 8192;
const MAX_COMBINATIONS = 1024;
const MAX_SIGNATURE_CHARS = 1_048_576;

interface Interval {
  start: number;
  end: number;
}

function inside(file: string, root: string): boolean {
  const relative = path.relative(root, file);
  return relative !== '' && relative !== '..' && !relative.startsWith('..' + path.sep)
    && !path.isAbsolute(relative);
}

// V8 omits nested ranges that have the same count as their enclosing range.
// Partition each function into hit/missed intervals so a disappearing zero-count
// block is visible on the first invocation that actually executes it.
function partition(ranges: Profiler.CoverageRange[]): number[] {
  const stack: Profiler.CoverageRange[] = [];
  const runs: number[] = [];
  let offset = ranges[0]?.startOffset ?? 0;

  function emit(end: number): void {
    const current = stack.at(-1);
    if (current === undefined || offset >= end) return;

    const hit = current.count > 0 ? 1 : 0;
    if (runs.at(-1) !== hit) runs.push(offset, hit);
    offset = end;
  }

  function finishThrough(limit: number): void {
    let current = stack.at(-1);
    while (current !== undefined && current.endOffset <= limit) {
      emit(current.endOffset);
      stack.pop();
      current = stack.at(-1);
    }
  }

  for (const range of ranges) {
    finishThrough(range.startOffset);
    emit(range.startOffset);
    stack.push(range);
  }
  finishThrough(Infinity);

  return runs;
}

/** A bounded ranking hint for one run. Block combinations do not describe ordered execution paths. */
export class CoverageNovelty {
  private readonly roots: string[] = [];
  private readonly adapter = path.dirname(fileURLToPath(import.meta.url));
  private readonly scripts = new Map<string, number>();
  private readonly ignored = new Set<string>();
  private readonly seen = new Map<string, Interval[]>();
  private readonly combinations = new Set<string>();
  private intervalCount = 0;
  private signatureChars = 0;

  constructor(sourceRoots: string[]) {
    for (const root of sourceRoots) {
      try {
        this.roots.push(realpathSync(root));
      } catch {
        // A missing root cannot contribute evidence.
      }
    }
  }

  observe(scripts: Profiler.ScriptCoverage[]): number {
    const blocks: { id: string; runs: number[]; end: number }[] = [];
    let size = 0;
    for (const script of scripts) {
      const source = this.projectScript(script.url);
      if (source === 0) continue;

      for (const fn of script.functions) {
        const root = fn.ranges[0];
        if (!fn.isBlockCoverage || root === undefined || root.count === 0) continue;
        size += fn.ranges.length;
        if (size > MAX_INTERVALS) return 0;

        const id = [source, root.startOffset, root.endOffset].join(':');
        blocks.push({ id, runs: partition(fn.ranges), end: root.endOffset });
      }
    }
    if (blocks.length === 0) return 0;

    const signature = blocks.map(block => block.id + ':' + block.runs.join(',')).sort().join(';');
    if (this.combinations.has(signature)) return 0;

    let novel = false;
    for (const { id, runs, end } of blocks) {
      for (let i = 0; i < runs.length; i += 2) {
        const key = id + ':' + runs[i + 1];
        const added = this.include(key, runs[i]!, runs[i + 2] ?? end);
        novel ||= added;
      }
    }

    const fits = this.combinations.size < MAX_COMBINATIONS
      && this.signatureChars + signature.length <= MAX_SIGNATURE_CHARS;
    if (fits) {
      this.combinations.add(signature);
      this.signatureChars += signature.length;
    }
    if (novel) return 2;
    return fits ? 1 : 0;
  }

  // Keep the union for each outcome, independent of the other blocks in this invocation.
  private include(key: string, start: number, end: number): boolean {
    const known = this.seen.get(key) ?? [];
    const covered = known.some(span => span.start <= start && end <= span.end);
    if (covered || this.intervalCount >= MAX_INTERVALS) return false;

    const rest = known.filter(span => {
      if (span.end < start || end < span.start) return true;
      start = Math.min(start, span.start);
      end = Math.max(end, span.end);
      return false;
    });
    rest.push({ start, end });
    this.intervalCount += rest.length - known.length;
    this.seen.set(key, rest);
    return true;
  }

  private projectScript(url: string): number {
    if (!url.startsWith('file:') || url.length > MAX_URL_CHARS || this.ignored.has(url)) return 0;
    const previous = this.scripts.get(url);
    if (previous !== undefined) return previous;
    if (this.scripts.size >= MAX_SCRIPTS) return 0;

    try {
      const lexical = fileURLToPath(url);
      const file = realpathSync(lexical);
      const dependency = lexical.split(path.sep).includes('node_modules') || file.split(path.sep).includes('node_modules');
      const local = !dependency && !inside(file, this.adapter) && this.roots.some(root => inside(file, root));
      if (local) {
        const id = this.scripts.size + 1;
        this.scripts.set(url, id);
        return id;
      }
    } catch {
      // Generated or removed scripts without a local source are ineligible.
    }
    if (this.ignored.size < MAX_SCRIPTS) this.ignored.add(url);
    return 0;
  }
}
