// Source-only sensitivity analysis. Never import the subjects or read campaign data.
'use strict';
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const [base, previous, adapter, primary] = process.argv.slice(2);
const ts = require(path.resolve(adapter, 'node_modules/typescript'));
assert.equal(ts.version, '5.9.2');
const hash = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const read = (...parts) => JSON.parse(fs.readFileSync(path.join(...parts), 'utf8'));
const byProject = (a, b) => a.project < b.project ? -1 : a.project > b.project ? 1 : 0;

function slug(name) {
  const value = name.toLowerCase().replace(/\.git$/, '');
  assert.match(value, /^[\w.-]+\/[\w.-]+$/);
  // The prosemirror-transform 1.12.5 package identifies a non-GitHub upstream.
  return value === 'npm/prosemirror-transform' ? 'code.haverbeke.berlin/prosemirror/prosemirror-transform' : value;
}

function record(folder, item, target, pin) {
  const source = fs.readFileSync(path.join(folder, target.module), 'utf8');
  const term = item.term || item.id;
  const project = slug(item.project);
  const moduleHash = hash(source);
  if (pin) assert.equal(moduleHash, pin, term);
  const origin = item.origin || {};
  const repo = origin.repository?.url || origin.repository;
  if (repo) {
    const name = repo.replace(/^.*github(?:\.com)?[:/]/i, '').split('#')[0].split('/tree/')[0].replace(/\/$/, '');
    assert.equal(slug(name), slug(origin.originalProject), term);
    assert.equal(slug(origin.project), project);
    if (slug(name) !== project) assert(origin.repositoryId, term);
  }
  const filename = '/' + term + '.ts';
  const tree = ts.createSourceFile(filename, source, ts.ScriptTarget.Latest, true);
  assert.deepEqual(tree.parseDiagnostics, [], term);
  return {term, project, kind:item.kind || 'prior', tree, target, moduleHash,
    repoChecked:Boolean(repo), repositoryId:origin.repositoryId ?? null, origin};
}

function subjects(directory) {
  return fs.readdirSync(path.join(directory, 'subjects')).sort().map(term => {
    const folder = path.join(directory, 'subjects', term);
    const item = read(folder, 'case.json');
    assert.equal(term, item.term);
    return record(path.join(folder, 'source'), item, item.target, item.pins[item.target.module]);
  }).sort(byProject);
}
const current = subjects(base);

const prior = read(previous, 'observer', 'manifest.json').map(item =>
  record(path.join(previous, 'subjects/ten', item.id), item, item.target, item.sourceSha256[item.target.module]));
for (const cohort of ['panel', 'coords']) {
  const targets = read(previous, 'observer', cohort, 'targets.json');
  for (const item of read(previous, 'observer', cohort, 'selection.json')) {
    const [module, line, text] = targets[item.term];
    prior.push(record(path.join(previous, 'subjects/eight', item.term), item, {module, line, text}, item.sha256));
  }
}
assert.equal(prior.length, 18);
if (primary) {
  prior.push(...subjects(primary));
  assert.equal(current.length, read(base,'selection.json').accepted.length);
} else {
  assert.equal(current.length, 105);
}

// Bind only these in-memory files. No library, package or import resolution.
const files = new Map([...current, ...prior].map(row => [row.tree.fileName, row.tree]));
assert.equal(files.size, current.length + prior.length);
const options = {noLib:true, noResolve:true, types:[], moduleDetection:ts.ModuleDetectionKind.Force};
const host = ts.createCompilerHost(options);
host.getSourceFile = name => files.get(name);
const checker = ts.createProgram([...files.keys()], options, host).getTypeChecker();

function visit(n, action) {
  action(n);
  ts.forEachChild(n, child => visit(child, action));
}

function targetFunction({tree, target, term}) {
  const line = offset => tree.getLineAndCharacterOfPosition(offset).line + 1;
  let found;
  visit(tree, n => {
    if (!ts.isFunctionLike(n) || !n.body) return;
    if (line(n.body.getStart(tree)) > target.line || line(n.body.end) < target.line) return;
    if (target.start !== undefined && (n.body.pos > target.start || n.body.end < target.end)) return;
    found = n;
  });
  assert(found, term);
  if (target.text && target.start !== undefined) {
    assert.equal(tree.text.slice(target.start, target.end), target.text, term);
  }
  return found;
}

function fingerprint(fn, normalized) {
  const symbols = new Map();
  function bind(name) {
    if (!ts.isIdentifier(name)) return;
    const symbol = checker.getSymbolAtLocation(name);
    if (symbol && !symbols.has(symbol)) symbols.set(symbol, symbols.size);
  }
  for (const p of fn.parameters) bind(p.name);
  visit(fn.body, n => {
    if (ts.isVariableDeclaration(n) || ts.isBindingElement(n)) bind(n.name);
  });

  // A single statement under an if may have braces. A returning arm needs no else.
  const single = n => ts.isBlock(n) && n.statements.length === 1 ? n.statements[0] : n;
  function sequence(nodes) {
    return nodes.flatMap(n => {
      const guard = ts.isIfStatement(n) && n.elseStatement && ts.isReturnStatement(single(n.thenStatement));
      if (!guard) return [encode(n)];
      return [['if', encode(n.expression), encode(single(n.thenStatement)), null], ...sequence([single(n.elseStatement)])];
    });
  }
  function encode(n) {
    if (ts.isIdentifier(n)) {
      const id = symbols.get(checker.getSymbolAtLocation(n));
      return id === undefined ? ['name', n.text] : ['binding', id];
    }
    if (normalized && ts.isBlock(n)) return ['block', sequence(n.statements)];
    if (normalized && ts.isIfStatement(n)) {
      return ['if', encode(n.expression), encode(single(n.thenStatement)),
        n.elseStatement ? encode(single(n.elseStatement)) : null];
    }
    const children = n.getChildren().filter(c => c.kind !== ts.SyntaxKind.SemicolonToken);
    return children.length ? [n.kind, ...children.map(encode)] : [n.kind, n.getText()];
  }
  return hash(JSON.stringify([fn.parameters.map(encode), encode(fn.body)]));
}

function describe(row) {
  const {term, project, kind, moduleHash, repositoryId, repoChecked, origin} = row;
  const fn = targetFunction(row);
  const name = origin.name || fn.name?.getText() || fn.parent.name?.getText() || '<anonymous>';
  const bodyHash = hash(fn.body.getText());
  if (origin.bodyHash) assert.equal(bodyHash, origin.bodyHash, term);
  return {term, project, kind, name, repositoryId, repoChecked, moduleHash, bodyHash,
    alpha:fingerprint(fn, false), normalized:fingerprint(fn, true)};
}

const rows = current.map(describe);
const earlier = prior.map(describe);
const owner = r => r.project.split('/')[0];
const distinct = (items, key) => new Set(items.map(key)).size;
const withIds = rows.filter(r => r.repositoryId);
assert.equal(distinct(withIds, r => r.repositoryId), withIds.length);

function groups(items, key) {
  const buckets = new Map();
  for (const row of items) {
    const id = key(row);
    if (!buckets.has(id)) buckets.set(id, []);
    buckets.get(id).push(row.term);
  }
  return [...buckets].filter(([, members]) => members.length > 1)
    .map(([id, members]) => ({id, members, representative:members[0]}));
}

function partition(key) {
  const duplicates = groups(rows, key);
  const drop = new Set(duplicates.flatMap(g => g.members.slice(1)));
  return {groups:duplicates, keep:rows.map(r => r.term).filter(t => !drop.has(t)), drop:[...drop]};
}

// Deliberately broad, manual sensitivity analysis. Differences in contracts are retained in the notes.
const reviewed = [
  ['hue', ['hue2rgb'], 'Four hue interpolators. Some use an extra variable or rescale comparisons.'],
  ['clamp', ['clamp','restrictToInterval'], 'Bounds may be reversed, rejected or tested in a different order.'],
  ['paeth', ['paeth','paethPredictor'], 'The PNG predictors compare squared or absolute distances.'],
  ['ordinal', ['ordinalIndicator','indicator','toOrdinal'], 'English ordinals with different ranges and output formats.'],
  ['hex', ['hexValue','hexDigit'], 'ASCII hex decoding with different invalid-input results.'],
  ['suffix', ['endsWith'], 'Suffix checks with different arguments and search implementations.']
];
const tasks = new Map(reviewed.flatMap(([id, names]) => names.map(name => [name, id])));
const overlap = key => {
  const keys = new Set(earlier.map(key));
  return [...new Set(rows.map(key).filter(id => keys.has(id)))].sort();
};
const report = {
  typescript:ts.version,
  method:{
    project:'Lowercase owner/repo, excluding .git. The former npm/prosemirror-transform key uses its own host.',
    alpha:'Parameter list and body containing the target. Rename bound parameters and locals by declaration order. Ignore trivia and semicolons.',
    normalized:'Also ignore braces around a single if arm and flatten else after an immediate return.',
    reviewed:'Manual task groups plus normalized matches. These groups do not establish copying or equivalence.',
    representative:'First lowercase project in code unit order, independent of observations.',
    reasons:Object.fromEntries(reviewed.map(([id,,note]) => [id,note]))
  },
  counts:{subjects:rows.length, projects:distinct(rows,r=>r.project), owners:distinct(rows,owner),
    repositoryUrls:rows.filter(r=>r.repoChecked).length, repositoryIds:withIds.length,
    previousSubjects:earlier.length, previousProjects:distinct(earlier,r=>r.project)},
  previousDuplicates:groups(earlier,r=>r.project),
  overlap:{projects:overlap(r=>r.project), owners:overlap(owner), modules:overlap(r=>r.moduleHash),
    bodies:overlap(r=>r.bodyHash), alpha:overlap(r=>r.alpha), normalized:overlap(r=>r.normalized)},
  alpha:partition(r=>r.alpha), normalized:partition(r=>r.normalized),
  reviewed:partition(r=>tasks.get(r.name) || r.normalized), owners:partition(owner),
  rows, earlier
};
const output = path.join(base, 'families.json');
const data = JSON.stringify(report, null, 2) + '\n';
if (fs.existsSync(output)) assert(fs.readFileSync(output, 'utf8') === data, 'Existing family report differs');
else fs.writeFileSync(output, data, {flag:'wx'});
console.log(report.counts, report.overlap);
for (const key of ['alpha','normalized','reviewed','owners']) {
  console.log(key, report[key].keep.length, report[key].groups.map(g=>g.members));
}
