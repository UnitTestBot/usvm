import { readFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import type { PropertyManifestWire } from '../src/execute-property.js';
import { prepareIntegerComparison } from './integer-comparison.js';

try {
  const [file, seed, count, extra] = process.argv.slice(2);
  const validArgs = file && seed && count && /^-?\d+$/.test(seed) && /^\d+$/.test(count);
  if (!validArgs || extra !== undefined) {
    throw new Error('Usage: node dist/offline/compare-cli.js <request.json> <seed> <count>');
  }

  const document: unknown = JSON.parse(await readFile(file, 'utf8'));
  const { manifest, sourceRoots } = parseInput(document, dirname(file));
  const compare = await prepareIntegerComparison(manifest, sourceRoots);
  const result = compare({ seed: Number(seed), count: Number(count) });
  process.stdout.write(JSON.stringify(result) + '\n');
} catch (error) {
  console.error(error instanceof Error ? error.message : String(error));
  process.exitCode = 1;
}

function parseInput(value: unknown, base: string) {
  const request = record(value);
  const entry = record(request.manifest ?? request.property ?? request);
  const { module, exportName } = record(entry.predicate);
  const propertyId = entry.propertyId ?? entry.id;
  const roots = request.sourceRoots ?? [request.sourceRoot ?? '.'];
  const configuration = record(request.configuration ?? {});

  for (const section of [request, configuration, entry]) {
    const explicit = section.examples !== undefined && (!Array.isArray(section.examples) || section.examples.length > 0);
    if (explicit || section.replayPath !== undefined) throw new Error('Examples and replay paths are unsupported');
  }

  if (!Array.isArray(roots) || !roots.length) throw new Error('Expected source roots');
  const sourceRoots = roots.map((root: unknown) => {
    if (typeof root !== 'string' || !root) throw new Error('Expected a source directory');
    return resolve(base, root);
  });

  const validIdentity = typeof propertyId === 'string' && propertyId.length > 0;
  const validPredicate = typeof module === 'string' && module.length > 0
    && typeof exportName === 'string' && exportName.length > 0;
  if (!validIdentity || !validPredicate || !Array.isArray(entry.inputs)) throw new Error('Invalid property manifest');
  if (entry.generator !== undefined || entry.precondition !== undefined) {
    throw new Error('Joint generators and preconditions are unsupported');
  }

  const manifest: PropertyManifestWire = {
    propertyId,
    predicate: { module, exportName, executionKind: 'sync' },
    inputs: entry.inputs.map((item: unknown) => {
      const input = record(item);
      if (typeof input.name !== 'string') throw new Error('Expected an input name');
      return { name: input.name, domain: input.domain };
    }),
  };

  return { manifest, sourceRoots };
}

function record(value: unknown): Record<string, unknown> {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) throw new Error('Expected a JSON object');
  return value as Record<string, unknown>;
}
