import { createReadStream } from 'node:fs';
import { appendFile, readdir, readFile } from 'node:fs/promises';
import type { Profiler } from 'node:inspector';
import path from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { admittedStatementLines } from './admitted-statement-lines.js';

interface StatementInput {
  url: string;
  source: string;
  sourceMapUrl?: string;
}

const rawDirectory = process.argv[2];
if (rawDirectory === undefined) throw new Error('Statement conversion requires a coverage directory');

const request: Buffer[] = [];
for await (const chunk of process.stdin) request.push(chunk as Buffer);
const selectedFiles = new Set(JSON.parse(Buffer.concat(request).toString('utf8')) as string[]);

const names = (await readdir(rawDirectory)).filter(name => name.endsWith('-usvm.json'));
if (names.length !== 1 || names[0] === undefined) throw new Error('Expected one admitted V8 report');

const rawReport = JSON.parse(await readFile(path.join(rawDirectory, names[0]), 'utf8')) as {
  result: Profiler.ScriptCoverage[];
};
const scripts = new Map(rawReport.result.map(script => [script.url, script]));
const output = path.join(rawDirectory, 'admitted-statement-lines.ndjson');
const inputs = createInterface({
  input: createReadStream(path.join(rawDirectory, 'statement-inputs.ndjson')),
  crlfDelay: Infinity,
});

for await (const line of inputs) {
  const input = JSON.parse(line) as StatementInput;
  if (!selectedFiles.has(fileURLToPath(input.url))) continue;

  const script = scripts.get(input.url);
  if (script === undefined) continue;

  const evidence = admittedStatementLines(script, input.source, input.sourceMapUrl);
  if (evidence !== undefined) await appendFile(output, JSON.stringify(evidence) + '\n');
}

// Statements are flushed first so a timeout during branch reconstruction preserves completed lines.
const sourceRoots = process.argv.slice(3);
if (sourceRoots.length > 0) {
  const { convertV8IfBranches } = await import('./coverage-branches.js');
  const branches = await convertV8IfBranches(rawDirectory, sourceRoots);
  process.stdout.write(JSON.stringify(branches));
}
