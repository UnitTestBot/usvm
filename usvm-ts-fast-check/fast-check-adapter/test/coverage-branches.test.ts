import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { cp, mkdir, mkdtemp, readFile, readdir, realpath, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import test from 'node:test';
import ts from 'typescript';
import { convertV8IfBranches, type GeneratedModuleIdentity } from '../src/coverage-branches.js';

const adapterRoot = path.resolve(fileURLToPath(new URL('../', import.meta.url)), '..');
const c8 = path.join(adapterRoot, 'node_modules/c8/bin/c8.js');

async function runCoverage(source: string): Promise<{
  root: string;
  raw: string;
  sourcePath: string;
}> {
  const root = await mkdtemp(path.join(os.tmpdir(), 'usvm-branch-test-'));
  const sourcePath = path.join(root, 'subject.ts');
  const raw = path.join(root, 'raw');
  await writeFile(sourcePath, source);

  const result = spawnSync(process.execPath, [
    c8,
    '--reporter=json',
    `--reports-dir=${path.join(root, 'report')}`,
    `--temp-directory=${raw}`,
    '--allowExternal',
    '--exclude=__usvm_no_default_excludes__',
    process.execPath,
    '--import',
    'tsx',
    sourcePath,
  ], { cwd: adapterRoot, encoding: 'utf8' });
  assert.equal(result.status, 0, result.stderr);

  return { root, raw, sourcePath };
}

async function runGeneratedCoverage(source: string, options: {
  newLine?: ts.NewLineKind;
  trailingLineBreak?: boolean;
} = {}): Promise<{
  root: string;
  raw: string;
  identity: GeneratedModuleIdentity;
}> {
  const root = await mkdtemp(path.join(os.tmpdir(), 'usvm-generated-branch-'));
  const sourceRoot = path.join(root, 'original');
  const generatedRoot = path.join(root, 'generated');
  await Promise.all([mkdir(sourceRoot), mkdir(generatedRoot)]);
  const originalPath = path.join(sourceRoot, 'subject.ts');
  const generatedModule = path.join(generatedRoot, 'subject.mjs');
  const raw = path.join(root, 'raw');
  await writeFile(originalPath, source);

  const output = ts.transpileModule(source, {
    fileName: originalPath,
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext,
      sourceMap: true, inlineSources: true, newLine: options.newLine ?? ts.NewLineKind.LineFeed },
  });
  const map = JSON.parse(output.sourceMapText ?? '{}') as Record<string, unknown>;
  map.file = path.basename(generatedModule);
  map.sourceRoot = '';
  map.sources = [originalPath];
  const sourceMap = JSON.stringify(map);
  const newLine = options.newLine === ts.NewLineKind.CarriageReturnLineFeed ? '\r\n' : '\n';
  const trailingLineBreak = options.trailingLineBreak === true ? newLine : '';
  const generatedSource = output.outputText.replace(/\/\/# sourceMappingURL=.*$/m,
    `//# sourceMappingURL=${path.basename(generatedModule)}.map`) + trailingLineBreak;
  await writeFile(generatedModule, generatedSource);
  await writeFile(`${generatedModule}.map`, sourceMap);

  const result = spawnSync(process.execPath, [
    c8, '--reporter=json', `--reports-dir=${path.join(root, 'report')}`,
    `--temp-directory=${raw}`, '--exclude-after-remap', '--allowExternal',
    '--exclude=__usvm_no_default_excludes__', process.execPath, generatedModule,
  ], { cwd: adapterRoot, encoding: 'utf8' });
  assert.equal(result.status, 0, result.stderr);

  const sha256 = (value: string): string => createHash('sha256').update(value).digest('hex');
  return { root, raw, identity: {
    originalPath: await realpath(originalPath), originalSha256: sha256(source),
    generatedModule: await realpath(generatedModule),
    generatedSha256: sha256(generatedSource), sourceMapSha256: sha256(sourceMap),
  } };
}

interface RawFunction {
  functionName: string;
  ranges: { startOffset: number; endOffset: number }[];
}

async function changeRawFunctions(
  raw: string,
  scriptName: string,
  change: (functions: RawFunction[]) => RawFunction[],
): Promise<void> {
  let scriptsChanged = 0;
  for (const name of await readdir(raw)) {
    if (!name.endsWith('.json')) continue;

    const reportPath = path.join(raw, name);
    const report = JSON.parse(await readFile(reportPath, 'utf8')) as {
      result: { url: string; functions: RawFunction[] }[];
    };
    const subject = report.result.find(script => script.url.endsWith(`/${scriptName}`));
    if (subject === undefined) continue;

    subject.functions = change(subject.functions);
    await writeFile(reportPath, JSON.stringify(report));
    scriptsChanged += 1;
  }
  assert.equal(scriptsChanged, 1);
}

test('generated JavaScript maps only original ordered if arms across true, false, and mixed runs', async () => {
  for (const [calls, hits] of [
    ['subject(1);', [1, 0]],
    ['subject(-1);', [0, 1]],
    ['subject(1); subject(-1);', [1, 1]],
  ] as const) {
    const fixture = await runGeneratedCoverage(`
export function subject(value: number): boolean {
  if (value > 0) { return true; }
  else { return false; }
}
${calls}
`);

    try {
      const report = await convertV8IfBranches(fixture.raw, [path.dirname(fixture.identity.originalPath)],
        fixture.identity);

      assert.deepEqual(report.files.map(file => file.path), [fixture.identity.originalPath]);
      assert.deepEqual(report.files[0]?.branches.map(branch => branch.arms.map(arm => arm.hits)), [hits]);
      assert.deepEqual(report.diagnostics, []);
    } finally {
      await rm(fixture.root, { recursive: true, force: true });
    }
  }
});

test('missing, duplicate, and changed generated maps cannot produce exact branch counts', async () => {
  const fixture = await runGeneratedCoverage(`
export function subject(value: number): boolean {
  if (value > 0) return true;
  else return false;
}
subject(1);
`);

  try {
    const sourceRoot = path.dirname(fixture.identity.originalPath);
    const changed = await convertV8IfBranches(fixture.raw, [sourceRoot], {
      ...fixture.identity, generatedSha256: '0'.repeat(64),
    });
    assert.deepEqual(changed.files, []);
    assert.equal(changed.diagnostics[0]?.code, 'coverage.branch.unsupported');

    const reports = (await readdir(fixture.raw)).filter(name => name.endsWith('.json'));
    const reportPath = path.join(fixture.raw, reports[0] as string);
    const rawReport = JSON.parse(await readFile(reportPath, 'utf8')) as {
      result?: { url: string }[];
      'source-map-cache'?: Record<string, unknown>;
    };
    const generatedUrl = rawReport.result?.find(script => script.url.includes('/subject.mjs'))?.url;
    assert.ok(generatedUrl);

    delete rawReport['source-map-cache']?.[generatedUrl];
    await writeFile(reportPath, JSON.stringify(rawReport));
    const missing = await convertV8IfBranches(fixture.raw, [sourceRoot], fixture.identity);
    assert.deepEqual(missing.files, []);
    assert.equal(missing.diagnostics.some(entry => entry.code === 'coverage.branch.unknown'), true);

    await cp(reportPath, path.join(fixture.raw, 'duplicate.json'));
    const duplicate = await convertV8IfBranches(fixture.raw, [sourceRoot], fixture.identity);
    assert.deepEqual(duplicate.files, []);
    assert.equal(duplicate.diagnostics.some(entry => entry.code === 'coverage.branch.ambiguous'), true);
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('generated identity preserves CRLF and trailing empty line lengths', async () => {
  for (const newLine of [ts.NewLineKind.LineFeed, ts.NewLineKind.CarriageReturnLineFeed]) {
    const fixture = await runGeneratedCoverage(`
export function subject(value: number): boolean {
  if (value > 0) { return true; }
  else { return false; }
}
subject(1);
`, { newLine, trailingLineBreak: true });

    try {
      const sourceRoot = path.dirname(fixture.identity.originalPath);
      const report = await convertV8IfBranches(fixture.raw, [sourceRoot], fixture.identity);

      assert.deepEqual(report.files.map(file => file.path), [fixture.identity.originalPath]);
      assert.deepEqual(report.files[0]?.branches.map(branch => branch.arms.map(arm => arm.hits)), [[1, 0]]);
      assert.deepEqual(report.diagnostics, []);

      const names = (await readdir(fixture.raw)).filter(name => name.endsWith('.json'));
      const reports = await Promise.all(names.map(async name => ({
        path: path.join(fixture.raw, name),
        data: JSON.parse(await readFile(path.join(fixture.raw, name), 'utf8')) as {
          'source-map-cache'?: Record<string, { lineLengths: number[] }>;
        },
      })));
      const generatedUrl = pathToFileURL(fixture.identity.generatedModule).href;
      const raw = reports.find(candidate => candidate.data['source-map-cache']?.[generatedUrl] !== undefined);
      const lengths = raw?.data['source-map-cache']?.[generatedUrl]?.lineLengths;
      assert.ok(raw);
      assert.ok(lengths);
      assert.equal(lengths.at(-1), 0);

      lengths[lengths.length - 1] = 1;
      await writeFile(raw.path, JSON.stringify(raw.data));
      const changed = await convertV8IfBranches(fixture.raw, [sourceRoot], fixture.identity);

      assert.deepEqual(changed.files, []);
      assert.equal(changed.diagnostics.some(entry => entry.code === 'coverage.branch.ambiguous'), true);
    } finally {
      await rm(fixture.root, { recursive: true, force: true });
    }
  }
});

test('real c8 and tsx preserve true, false, mixed, and nested TypeScript arms', async () => {
  for (const [calls, expected] of [
    ['nested(20);', [[1, 0], [1, 0]]],
    ['nested(-1);', [[0, 1], [0, 0]]],
    ['nested(20); nested(5); nested(-1);', [[2, 1], [1, 1]]],
  ] as const) {
    const fixture = await runCoverage(`
export function nested(value: number): string {
  if (value > 0) {
    if (value > 10) {
      return 'large';
    } else {
      return 'small';
    }
  } else {
    return 'negative';
  }
}
${calls}
`);

    try {
      const report = await convertV8IfBranches(fixture.raw, [fixture.root]);
      const branches = report.files[0]?.branches ?? [];

      assert.deepEqual(branches.map(branch => branch.arms.map(arm => arm.hits)), expected);
      assert.deepEqual(branches.map(branch => branch.location.start.line), [3, 4]);
      assert.deepEqual(report.diagnostics, []);
    } finally {
      await rm(fixture.root, { recursive: true, force: true });
    }
  }
});

test('if without else observes an actual false successor and rejects throwing conditions', async () => {
  const fixture = await runCoverage(`
function gate(value: number): boolean {
  if (value < 0) throw new Error('guard failed');
  return value > 0;
}
function subject(value: number): number {
  if (gate(value)) {
    return 1;
  }
  return 0;
}
for (const value of [-1, 1]) {
  try { subject(value); } catch { /* expected */ }
}
`);

  try {
    const report = await convertV8IfBranches(fixture.raw, [fixture.root]);

    assert.equal(report.files[0]?.branches.some(branch => branch.location.start.line === 7), false);
    assert.equal(report.diagnostics.some(diagnostic => diagnostic.code === 'coverage.branch.ambiguous'), true);
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('if without else maps both arms when the true arm terminates', async () => {
  for (const [calls, expected] of [
    ['subject(1);', [1, 0]],
    ['subject(-1);', [0, 1]],
    ['subject(1); subject(-1);', [1, 1]],
  ] as const) {
    const fixture = await runCoverage(`
function subject(value: number): number {
  if (value > 0) {
    return 1;
  }
  return 0;
}
${calls}
`);

    try {
      const report = await convertV8IfBranches(fixture.raw, [fixture.root]);

      assert.deepEqual(report.files[0]?.branches[0]?.arms.map(arm => arm.hits), expected);
      assert.deepEqual(report.diagnostics, []);
    } finally {
      await rm(fixture.root, { recursive: true, force: true });
    }
  }
});

test('omitted methods and nested functions cannot borrow enclosing V8 counters', async () => {
  const fixture = await runCoverage(`
class Base {
  unusedMethod(value: number): number {
    let result = 0;
    if (value > 0) { result = 1; } else { result = -1; }
    return result;
  }
}
class Subject extends Base {
  run(value: number): number {
    function unusedNested(value: number): number {
      let result = 0;
      if (value > 0) { result = 1; } else { result = -1; }
      return result;
    }
    if (value > 0) { return 1; } else { return 0; }
  }
}
const subject = new Subject();
subject.run(1);
subject.run(-1);
`);

  try {
    // Admitted snapshots can omit uninvoked functions entirely. Reproduce that
    // raw report shape independently of the Node release and its lazy parsing.
    await changeRawFunctions(fixture.raw, 'subject.ts', functions => functions.filter(fn =>
      fn.functionName !== 'unusedMethod' && fn.functionName !== 'unusedNested'));

    const report = await convertV8IfBranches(fixture.raw, [fixture.root]);

    assert.deepEqual(report.files[0]?.branches.map(branch => ({
      line: branch.location.start.line,
      hits: branch.arms.map(arm => arm.hits),
    })), [{ line: 16, hits: [1, 1] }]);
    assert.deepEqual(report.diagnostics.map(entry => entry.code),
      ['coverage.branch.ambiguous', 'coverage.branch.ambiguous']);
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('if without else measures the missing edge through conservation at a shared join', async () => {
  for (const [calls, expected] of [
    ['subject(1);', [1, 0]],
    ['subject(-1);', [0, 1]],
    ['subject(1); subject(-1);', [1, 1]],
  ] as const) {
    const fixture = await runCoverage(`
function subject(value: number): number {
  let result = 1;
  if (value > 0) { result = 1; }
  return result;
}
${calls}
`);
    try {
      const report = await convertV8IfBranches(fixture.raw, [fixture.root]);

      assert.deepEqual(report.files[0]?.branches[0]?.arms.map(arm => arm.hits), expected);
      assert.deepEqual(report.diagnostics, []);
    } finally {
      await rm(fixture.root, { recursive: true, force: true });
    }
  }
});

test('a throwing condition cannot create a false-edge count at a shared join', async () => {
  const fixture = await runCoverage(`
function gate(value: number): boolean { if (value < 0) throw new Error('expected'); return value > 0; }
function subject(value: number): number {
  let result = 1;
  if (gate(value)) { result = 1; }
  return result;
}
for (const value of [-1, 1]) { try { subject(value); } catch {} }
`);
  try {
    const report = await convertV8IfBranches(fixture.raw, [fixture.root]);

    assert.equal(report.files[0]?.branches.some(branch => branch.location.start.line === 5), false);
    assert.ok(report.diagnostics.some(entry => entry.code === 'coverage.branch.ambiguous'));
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('a conserving set of enclosing counters is ambiguous without its own function range', async () => {
  const fixture = await runGeneratedCoverage(`
export function owner(): number {
  function inner(value: number): number {
    if (value > 0) { return 1; } else { return 2; }
  }
  return inner(1);
}
owner();
`);

  try {
    await changeRawFunctions(fixture.raw, 'subject.mjs', functions => {
      const inner = functions.find(fn => fn.functionName === 'inner');
      const owner = functions.find(fn => fn.functionName === 'owner');
      assert.ok(inner && owner);
      assert.ok(inner.ranges.length > 1);
      const enclosing = { ...owner, ranges: [...owner.ranges, ...inner.ranges.slice(1)] };
      return functions.filter(fn => fn !== inner).map(fn => fn === owner ? enclosing : fn);
    });

    const roots = [path.dirname(fixture.identity.originalPath)];
    const report = await convertV8IfBranches(fixture.raw, roots, fixture.identity);

    assert.deepEqual(report.files[0]?.branches ?? [], []);
    assert.deepEqual(report.diagnostics.map(entry => entry.code), ['coverage.branch.ambiguous']);
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('several static blocks retain their own arm counts across overlapping class initializers', async () => {
  const fixture = await runGeneratedCoverage(`
let count = 0;
export class Subject {
  static {
    if (count === 0) { count += 1; } else { count += 2; }
    class Inner {
      static {
        if (count === 1) { count += 3; } else { count += 7; }
        count += 4;
      }
    }
  }
  run(value: number): number {
    if (value > 0) { return 1; } else { return 0; }
  }
  static {
    if (count === 0) { count += 5; } else { count += 6; }
  }
}
new Subject().run(1);
`);

  try {
    const roots = [path.dirname(fixture.identity.originalPath)];
    const complete = await convertV8IfBranches(fixture.raw, roots, fixture.identity);

    assert.deepEqual(complete.diagnostics, []);
    assert.deepEqual(complete.files[0]?.branches.map(branch => branch.arms.map(arm => arm.hits)),
      [[1, 0], [1, 0], [1, 0], [0, 1]]);

    await changeRawFunctions(fixture.raw, 'subject.mjs', functions => {
      const initializers = functions.filter(fn => fn.functionName === '<static_initializer>');
      const starts = initializers.map(fn => fn.ranges[0]?.startOffset ?? -1);
      assert.equal(starts.length, 2);

      const nestedStart = Math.max(...starts);
      return functions.filter(fn => fn.functionName !== '<static_initializer>' ||
        fn.ranges[0]?.startOffset !== nestedStart);
    });
    const incomplete = await convertV8IfBranches(fixture.raw, roots, fixture.identity);

    assert.deepEqual(incomplete.diagnostics.map(entry => entry.code), ['coverage.branch.ambiguous']);
    assert.deepEqual(incomplete.files[0]?.branches.map(branch => branch.arms.map(arm => arm.hits)),
      [[1, 0], [1, 0], [0, 1]]);
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('an uncalled function cannot inherit exact if counts from its containing script', async () => {
  const fixture = await runCoverage(`
function neverCalled(value: number): number {
  let result = 0;
  if (value > 0) { result = 1; }
  return result;
}
function subject(value: number): number {
  if (value > 0) { return 1; } else { return 2; }
}
subject(1);
`);
  try {
    const report = await convertV8IfBranches(fixture.raw, [fixture.root]);

    assert.deepEqual(report.files[0]?.branches.map(branch => branch.arms.map(arm => arm.hits)), [[1, 0]]);
    assert.equal(report.files[0]?.branches.some(branch => branch.location.start.line === 4), false);
    assert.ok(report.diagnostics.some(entry => entry.code === 'coverage.branch.ambiguous'));
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('duplicate V8 scripts remain ambiguous', async () => {
  const fixture = await runCoverage(`
function subject(value: number): number {
  if (value > 0) return 1;
  else return 0;
}
subject(1);
`);

  try {
    const reports = (await readdir(fixture.raw)).filter(name => name.endsWith('.json'));
    let scriptReport: string | undefined;
    for (const name of reports) {
      const report = JSON.parse(await readFile(path.join(fixture.raw, name), 'utf8')) as {
        result?: { url: string }[];
      };

      if (report.result?.some(script => script.url.endsWith('/subject.ts'))) {
        scriptReport = name;
        break;
      }
    }
    assert.ok(scriptReport);
    await cp(path.join(fixture.raw, scriptReport), path.join(fixture.raw, 'duplicate.json'));

    const duplicate = await convertV8IfBranches(fixture.raw, [fixture.root]);

    assert.deepEqual(duplicate.files, []);
    assert.equal(duplicate.diagnostics[0]?.code, 'coverage.branch.ambiguous');
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('unmapped source-map positions do not produce branch counts', async () => {
  const fixture = await runCoverage(`
function subject(value: number): number {
  if (value > 0) return 1;
  else return 0;
}
subject(1);
`);

  try {
    let changed = 0;
    for (const name of await readdir(fixture.raw)) {
      if (!name.endsWith('.json')) continue;

      const reportPath = path.join(fixture.raw, name);
      const report = JSON.parse(await readFile(reportPath, 'utf8')) as {
        'source-map-cache'?: Record<string, { data: { mappings: string } }>;
      };
      const entry = Object.entries(report['source-map-cache'] ?? {})
        .find(([url]) => url.endsWith('/subject.ts'))?.[1];
      if (entry === undefined) continue;

      entry.data.mappings = '';
      await writeFile(reportPath, JSON.stringify(report));
      changed += 1;
    }
    assert.ok(changed > 0);

    const converted = await convertV8IfBranches(fixture.raw, [fixture.root]);

    assert.deepEqual(converted.files[0]?.branches, []);
    assert.equal(converted.diagnostics[0]?.code, 'coverage.branch.ambiguous');
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('function, script, switch, conditional, and logical ranges are not if arms', async () => {
  const fixture = await runCoverage(`
function subject(value: number): boolean {
  switch (value) {
    case 1: return value > 0 && value < 2;
    default: return value === 0 ? true : false;
  }
}
subject(1);
`);

  try {
    const converted = await convertV8IfBranches(fixture.raw, [fixture.root]);

    assert.deepEqual(converted.files[0]?.branches, []);
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('if ranges inside loops are explicitly unsupported', async () => {
  const fixture = await runCoverage(`
function subject(value: number): number {
  for (let index = 0; index < 2; index += 1) {
    if (value > index) return index;
    else value += 1;
  }
  return -1;
}
subject(1);
`);

  try {
    const converted = await convertV8IfBranches(fixture.raw, [fixture.root]);

    assert.deepEqual(converted.files[0]?.branches, []);
    assert.equal(converted.diagnostics[0]?.code, 'coverage.branch.unsupported');
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('early exits and UTF-16 columns retain exact source positions', async () => {
  const fixture = await runCoverage(`
function subject(value: number): number {
  const marker = '😀'; if (value < 0) return -1;
  if (value > 0) return marker.length;
  return 0;
}
subject(-1);
subject(1);
`);

  try {
    const converted = await convertV8IfBranches(fixture.raw, [fixture.root]);
    const branches = converted.files[0]?.branches ?? [];

    assert.deepEqual(branches.map(branch => branch.arms.map(arm => arm.hits)), [[1, 1], [1, 0]]);
    assert.equal(branches[0]?.location.start.column, 27);
    assert.deepEqual(converted.diagnostics, []);
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});

test('declaration-first arms use arm entries rather than nested function invocation counts', async () => {
  const fixture = await runCoverage(`
export function declaredFirst(value: number): string {
  if (value > 0) {
    function positive(): string { return 'yes'; }
    positive();
    return positive();
  } else {
    function negative(): string { return 'no'; }
    if (value === 0) negative();
    return 'no';
  }
}
declaredFirst(1);
declaredFirst(0);
declaredFirst(-1);
`);

  try {
    const report = await convertV8IfBranches(fixture.raw, [fixture.root]);
    const outer = report.files[0]?.branches.find(branch => branch.location.start.line === 3);

    assert.notEqual(outer, undefined, JSON.stringify(report.diagnostics));
    assert.deepEqual(outer?.arms.map(arm => arm.hits), [1, 2]);
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
});
