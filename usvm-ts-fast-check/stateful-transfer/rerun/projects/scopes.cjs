// Reconcile the observer's UTF-16 expression offsets with the original TS functions.
'use strict';
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const readline = require('node:readline');

const [base, adapter, inventory, extraInventory] = process.argv.slice(2);
const ts = require(path.resolve(adapter, 'node_modules/typescript'));
assert.equal(ts.version, '5.9.2');
const hash = data => crypto.createHash('sha256').update(data).digest('hex');
const read = (...parts) => JSON.parse(fs.readFileSync(path.join(base, ...parts), 'utf8'));

// Independent manual inventory of the ten full modules: function, predicate lines, file if count.
const modules = {
  'binary-search': ['binarySearch', [32, 37, 42], 5],
  'clamp': ['clamp', [7], 5],
  'levenshtein': ['levenshtein', [14, 24, 34, 48, 50], 5],
  'priority-queue': ['sinkUsingComparator', [84, 90], 15],
  'mathgl-row': ['getIndexedRelativeAccessRow', [20, 25], 5],
  'mediabunny-ulaw': ['fromUlaw', [50], 7],
  'motion-clamp': ['clamp', [2, 3], 2],
  'msb': ['getMSB', [58], 16],
  'pixi-colors': ['multiplyHexColors', [8, 9], 2],
  'zrender-angle': ['normalizeRadian', [6], 1]
};

function inspect(text, target) {
  const tree = ts.createSourceFile('module.ts', text, ts.ScriptTarget.Latest, true);
  assert.deepEqual(tree.parseDiagnostics, []);
  const line = at => tree.getLineAndCharacterOfPosition(at).line + 1;
  const span = node => ({
    start: node.getStart(tree), end: node.end, line: line(node.getStart(tree)), endLine: line(node.end - 1)
  });
  const conditions = [];
  const owners = new Map();
  const matches = [];

  // Each statement belongs only to its nearest enclosing function, even in a nested callback.
  function walk(node, owner) {
    if (ts.isFunctionLike(node) && node.body) owner = node;
    if (ts.isStatement(node) && !ts.isBlock(node) &&
        node.end === target.end && node.getStart(tree) === target.start) {
      assert.equal(node.getText(tree), target.text);
      matches.push(owner);
    }
    if (ts.isIfStatement(node)) {
      const expression = node.expression;
      const at = expression.getStart(tree);
      conditions.push({at, end: expression.end, line: line(at), predicate: expression.getText(tree)});
      owners.set(at, owner);
    }
    ts.forEachChild(node, child => walk(child, owner));
  }
  walk(tree, null);
  assert.equal(matches.length, 1);
  const fn = matches[0];
  assert(fn && fn.body);
  assert.equal(owners.size, conditions.length);

  const name = (fn.name || fn.parent.name)?.getText(tree);
  const at = [], excludedAt = [];
  for (const [offset, owner] of owners) {
    if (owner === fn) at.push(offset);
    else excludedAt.push(offset);
  }
  const scope = {...span(fn), body: span(fn.body), kind: ts.SyntaxKind[fn.kind]};
  return {name, scope, at, excludedAt, targetLine: line(target.start), conditions};
}

function observed(item) {
  const {term, target, kind, origin, project} = item;
  const text = fs.readFileSync(path.join(base, 'subjects', term, 'source', target.module), 'utf8');
  assert.equal(hash(text), item.pins[target.module]);
  const receipt = read('preflight', term + '.json');
  assert.equal(receipt.typescript, ts.version);
  assert.deepEqual(receipt.target, target);
  const {name, scope, at, excludedAt, conditions, targetLine} = inspect(text, target);
  assert.deepEqual(conditions, receipt.conditions, term);
  assert.equal(targetLine, target.line);
  assert(at.length > 0);
  const row = {project, kind, module: target.module, name, scope, at, excludedAt,
    denominator: 2 * at.length, fileDenominator: 2 * conditions.length};

  if (kind === 'numeric' || kind === 'encoded') {
    assert.equal(name, 'subject');
    assert.equal(hash(text.slice(scope.body.start, scope.body.end)), origin.bodyHash);
    assert.equal(at.length, origin.conditions);
    assert.deepEqual(excludedAt, []);
    row.name = origin.name;
  } else {
    const lines = conditions.filter(c => at.includes(c.at)).map(c => c.line);
    assert.deepEqual([name, lines, conditions.length], modules[term], term);
  }
  return row;
}

function original(item, row, source) {
  const {origin, target} = item;
  for (const key of ['project', 'package', 'version', 'corpus', 'sourceLine', 'file', 'sha256']) {
    assert.equal(source[key], origin[key], item.term);
  }
  assert.equal(hash(source.text), origin.sha256);
  assert.equal(hash(source.text.slice(origin.start, origin.end)), origin.bodyHash);
  const delta = origin.start - row.scope.body.start;
  const start = target.start + delta;
  const end = target.end + delta;
  const result = inspect(source.text, {start, end, text: target.text});
  assert.equal(result.name, origin.name);
  assert.equal(result.scope.body.start, origin.start);
  assert.equal(result.scope.body.end, origin.end);
  assert.equal(result.scope.body.line, origin.line);
  assert.deepEqual(result.at, row.at.map(offset => offset + delta));
  return {file: origin.file, sha256: origin.sha256, package: origin.package, version: origin.version,
    corpus: origin.corpus, sourceLine: origin.sourceLine, bodyHash: origin.bodyHash, scope: result.scope,
    target: {start, end, line: result.targetLine}, delta, at: result.at, excludedAt: result.excludedAt};
}

async function main() {
  const cases = {};
  const wanted = new Map();
  for (const term of fs.readdirSync(path.join(base, 'subjects')).sort()) {
    const item = read('subjects', term, 'case.json');
    assert.equal(item.term, term);
    cases[term] = observed(item);
    if (item.origin?.bodyHash) wanted.set(item.origin.sha256, item);
  }
  const rows = Object.values(cases);
  if (extraInventory) {
    assert.equal(rows.length, read('selection.json').accepted.length);
    assert.equal(rows.length, wanted.size);
  } else {
    assert.equal(rows.length, 105);
    assert.equal(wanted.size, 95);
    for (const term of Object.keys(modules)) assert(cases[term]);
  }

  for (const input of [inventory, extraInventory].filter(Boolean)) {
    const lines = readline.createInterface({input: fs.createReadStream(input), crlfDelay: Infinity});
    for await (const line of lines) {
      const source = JSON.parse(line);
      const item = wanted.get(source.sha256);
      if (!item || item.origin.corpus !== source.corpus || item.origin.sourceLine !== source.sourceLine) continue;
      const row = cases[item.term];
      row.origin = original(item, row, source);
      wanted.delete(source.sha256);
      if (wanted.size === 0) break;
    }
  }
  assert.equal(wanted.size, 0, 'Missing original modules');

  const totals = {
    subjects: rows.length,
    denominator: rows.reduce((n, r) => n + r.denominator, 0),
    fileDenominator: rows.reduce((n, r) => n + r.fileDenominator, 0),
    excludedIfs: rows.reduce((n, r) => n + r.excludedAt.length, 0)
  };
  const report = {typescript: ts.version, totals, cases,
    offsets: 'Zero-based UTF-16, exclusive ends, one-based lines. at marks the start of each if expression.',
    scope: 'Count both outcomes per if in the function owning the target statement. Exclude other functions.',
    origin: 'For extracted bodies, add delta to observer offsets. Only origin offsets refer to the upstream file.'};
  const file = path.join(base, 'scopes.json');
  const data = JSON.stringify(report, null, 2) + '\n';
  if (fs.existsSync(file)) assert(fs.readFileSync(file, 'utf8') === data, 'Existing scopes report differs');
  else fs.writeFileSync(file, data, {flag: 'wx'});
  console.log(totals);
}

main().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
