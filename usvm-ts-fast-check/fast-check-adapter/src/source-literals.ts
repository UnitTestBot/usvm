import { createHash } from 'node:crypto';
import { readFile, stat } from 'node:fs/promises';
import path from 'node:path';
import ts from 'typescript';
import { adapterDiagnostic } from './diagnostics.js';
import { resolveModule, type ResolvedModule } from './entry-point.js';
import type { PropertyManifestWire } from './execute-property.js';
import { ProtocolError } from './js-value.js';

const maxModules = 64;
const maxMagnitudes = 4096;
const maxSourceBytes = 4 * 1024 * 1024;
const typeScriptSource = /(?<!\.d)\.(?:[cm]?ts|tsx)$/;

export interface SourceSampling {
  sources: Array<{ rootIndex: number; module: string; sha256: string }>;
  truncated: boolean;
}

/** Traverse the entry modules and their static local imports breadth first, in source order. */
export async function sourceLiterals(manifest: PropertyManifestWire, roots: string[]) {
  type Origin = Pick<ResolvedModule, 'root' | 'rootIndex'>;
  const modules = new Map<string, Origin | undefined>([[manifest.predicate.module, undefined]]);
  if (manifest.precondition !== undefined) modules.set(manifest.precondition.module, undefined);

  const visited = new Set<string>();
  const magnitudes = new Set<number>();
  const sampling: SourceSampling = { sources: [], truncated: false };
  let remainingBytes = maxSourceBytes;
  for (const [module, importer] of modules) {
    const resolved = await resolveSource(module, importer ? [importer.root] : roots);
    if (resolved === undefined) continue;

    const { file, root } = resolved;
    const rootIndex = importer?.rootIndex ?? resolved.rootIndex;
    if (visited.has(file) || !typeScriptSource.test(file)) continue;
    visited.add(file);

    const { size } = await stat(file);
    if (size > remainingBytes) {
      sampling.truncated = true;
      continue;
    }

    const bytes = await readFile(file);
    if (bytes.length > remainingBytes) {
      sampling.truncated = true;
      continue;
    }
    remainingBytes -= bytes.length;
    sampling.sources.push({
      rootIndex,
      module: path.relative(root, file).split(path.sep).join('/'),
      sha256: createHash('sha256').update(bytes).digest('hex'),
    });

    const source = ts.createSourceFile(file, bytes.toString('utf8'), ts.ScriptTarget.Latest);
    collectMagnitudes(source, magnitudes);
    if (magnitudes.size === maxMagnitudes) {
      sampling.truncated = true;
      break;
    }

    for (const dependency of localImports(source)) {
      if (modules.has(dependency)) continue;
      if (modules.size >= maxModules) {
        sampling.truncated = true;
        break;
      }
      modules.set(dependency, { root, rootIndex });
    }
  }

  return { magnitudes: [...magnitudes], sampling };
}

function collectMagnitudes(source: ts.SourceFile, magnitudes: Set<number>): void {
  const pending: ts.Node[] = [source];
  while (pending.length > 0 && magnitudes.size < maxMagnitudes) {
    const node = pending.pop()!;
    if (ts.isNumericLiteral(node)) {
      const value = Number(node.text);
      if (Number.isFinite(value)) magnitudes.add(value);
    }
    const children: ts.Node[] = [];
    ts.forEachChild(node, child => { children.push(child); });
    for (let i = children.length - 1; i >= 0; i--) pending.push(children[i]!);
  }
}

function* localImports(source: ts.SourceFile): Iterable<string> {
  for (const statement of source.statements) {
    if (!ts.isImportDeclaration(statement) && !ts.isExportDeclaration(statement)) continue;
    const isImport = ts.isImportDeclaration(statement);
    const typeOnly = isImport ? statement.importClause?.isTypeOnly : statement.isTypeOnly;
    if (typeOnly) continue;

    const bindings = isImport ? statement.importClause?.namedBindings : statement.exportClause;
    const hasDefault = isImport && statement.importClause?.name !== undefined;
    const onlyTypes = !hasDefault && bindings && (ts.isNamedImports(bindings) || ts.isNamedExports(bindings))
      && bindings.elements.length > 0 && bindings.elements.every(element => element.isTypeOnly);
    if (onlyTypes) continue;

    const target = statement.moduleSpecifier;
    if (target === undefined || !ts.isStringLiteral(target) || !/^\.\.?\//.test(target.text)) continue;
    yield path.resolve(path.dirname(source.fileName), target.text);
  }
}

function candidates(module: string): string[] {
  if (/\.[cm]?js$/.test(module)) return [module, module.replace(/\.([cm]?)js$/, '.$1ts')];
  if (typeScriptSource.test(module)) return [module];

  return [module, `${module}.ts`, `${module}.tsx`, path.join(module, 'index.ts'), path.join(module, 'index.tsx')];
}

async function resolveSource(module: string, roots: string[]): Promise<ResolvedModule | undefined> {
  for (const candidate of candidates(module)) {
    try {
      return await resolveModule(candidate, roots, 'inputSampling');
    } catch (error: unknown) {
      const missing = error instanceof ProtocolError && error.code === adapterDiagnostic.entryPointModuleNotFound.code;
      if (!missing) throw error;
    }
  }

  return undefined;
}
