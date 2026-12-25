'use strict';

// H53. Replay the frozen, explicit history of a self-contained synchronous TS property.
// A positive ID means the condition evaluated truthy, a negative ID means falsy.
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const {createRequire} = require('node:module');
const {createHash} = require('node:crypto');
const {performance} = require('node:perf_hooks');

const started = performance.now();
const args = process.argv.slice(2);
assert.equal(args.length, 3, 'Usage: node trace.cjs request.json trace.json full|simple');
const [requestFile, traceFile, mode] = args;
assert(['full', 'simple'].includes(mode), 'Expected full or simple');
assert(process.env.PBT_MODULES, 'Set PBT_MODULES to the fast-check adapter directory');
const load = createRequire(path.resolve(process.env.PBT_MODULES, 'package.json'));
const ts = load('typescript');
const sha = value => createHash('sha256').update(value).digest('hex');

const requestBytes = fs.readFileSync(requestFile);
const request = JSON.parse(requestBytes.toString('utf8'));
const {property, configuration} = request;
const {examples, observationRequest, numRuns} = configuration;
assert.equal(property.predicate.exportName, 'property');
assert.equal(property.predicate.module, 'property.ts');
assert.equal(property.precondition == null, true, 'Explicit histories with preconditions require admission records');
assert.equal(path.resolve(request.sourceRoot), path.resolve('source'));
const bytes = fs.readFileSync(path.join(request.sourceRoot, property.predicate.module));
const sha256 = sha(bytes);
assert.deepEqual(observationRequest.sources, [{module: 'property.ts', sha256}]);
const code = bytes.toString('utf8');
assert(Buffer.from(code).equals(bytes), 'Invalid UTF-8 source');
assert(!code.includes('__pairObserve'), 'Reserved probe identifier already present');

assert(Array.isArray(examples) && examples.length > 0);
assert.equal(examples.length, numRuns, 'Expected all runs to be explicit');
assert(Array.isArray(property.inputs) && property.inputs.length > 0);
const domains = property.inputs.map(({domain}) => {
    assert.equal(domain.kind, 'integer');
    assert(Number.isSafeInteger(domain.min) && Number.isSafeInteger(domain.max));
    assert(domain.min <= domain.max);
    return domain;
});

const tuples = examples.map((row, index) => {
    assert(Array.isArray(row));
    assert.equal(row.length, domains.length, 'Input width at example ' + index);
    return row.map((entry, i) => {
        assert.equal(entry.kind, 'number');
        assert.equal(entry.value, 'finite');
        assert.match(entry.bits, /^[0-9a-f]{16}$/i);
        const value = Buffer.from(entry.bits, 'hex').readDoubleBE();
        const {min, max} = domains[i];
        assert(Number.isSafeInteger(value) && min <= value && value <= max,
            'Out-of-domain input at example ' + index + ', parameter ' + i);
        return value;
    });
});
const inputHash = sha(examples.map(row => row.map(v => v.bits).join(',')).join('\n'));
const sites = [];

function instrument(context) {
    const f = context.factory;
    return file => {
        const predicates = file.statements.filter(s => ts.isFunctionDeclaration(s) && s.name?.text === 'property');
        assert.equal(predicates.length, 1, 'Expected a single top-level property');
        const predicate = predicates[0];
        assert.equal(predicate.parameters.length, domains.length);

        function watch(kind, original, value) {
            const id = sites.length + 1;
            const start = original.getStart(file);
            const end = original.getEnd();
            assert(start >= 0 && start < end && end <= code.length);
            assert.equal(code.slice(start, end), original.getText(file));
            sites.push({id, kind, start, end});

            // Both modes use the same IDs, even for nested expressions with identical spans.
            if (mode === 'simple' && (kind === '&&' || kind === '||')) return value;
            return f.createCallExpression(f.createIdentifier('__pairObserve'), undefined,
                [f.createNumericLiteral(id), value]);
        }

        function visit(node) {
            if (node === predicate) return node;
            const x = ts.visitEachChild(node, visit, context);

            if (ts.isIfStatement(node)) {
                return f.updateIfStatement(x, watch('if', node.expression, x.expression), x.thenStatement, x.elseStatement);
            }
            if (ts.isForStatement(node) && node.condition) {
                return f.updateForStatement(x, x.initializer, watch('for', node.condition, x.condition), x.incrementor, x.statement);
            }
            if (ts.isWhileStatement(node)) {
                return f.updateWhileStatement(x, watch('while', node.expression, x.expression), x.statement);
            }
            if (ts.isDoStatement(node)) {
                return f.updateDoStatement(x, x.statement, watch('do', node.expression, x.expression));
            }
            if (ts.isConditionalExpression(node)) {
                return f.updateConditionalExpression(x, watch('?:', node.condition, x.condition),
                    x.questionToken, x.whenTrue, x.colonToken, x.whenFalse);
            }
            if (ts.isBinaryExpression(node)) {
                const op = node.operatorToken.kind;
                if (op === ts.SyntaxKind.AmpersandAmpersandToken || op === ts.SyntaxKind.BarBarToken) {
                    // ETS attributes this branch to the entire binary expression. Only evaluate
                    // the left operand here, once. The unmodified operator decides about the right.
                    const left = watch(node.operatorToken.getText(file), node, x.left);
                    return f.updateBinaryExpression(x, left, x.operatorToken, x.right);
                }
            }
            return x;
        }

        return ts.visitNode(file, visit);
    };
}

let active = null;
function observe(id, value) {
    assert(active !== null && sites[id - 1]?.id === id, 'Unexpected decision outside a property execution');
    active.push(value ? id : -id);
    return value;
}

function compile(before) {
    const result = ts.transpileModule(code, {
        fileName: 'property.ts',
        compilerOptions: {target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS},
        reportDiagnostics: true,
        transformers: {before},
    });
    assert.equal(result.diagnostics.length, 0, result.diagnostics.map(d => d.messageText).join('\n'));
    const moduleExports = {};
    new Function('exports', '__pairObserve', result.outputText)(moduleExports, observe);
    assert.equal(typeof moduleExports.property, 'function');
    assert.equal(moduleExports.property.length, domains.length);
    return moduleExports.property;
}

const plain = compile([]);
const traced = compile([instrument]);
const ready = performance.now();
const hitSet = new Set();
const pairMap = new Map();
const records = [];
let events = 0;
let transitions = 0;

for (const [index, tuple] of tuples.entries()) {
    const expected = plain(...tuple);
    assert.equal(expected, true, 'Plain JS property failed at example ' + index);
    const trace = [];
    active = trace;
    try {
        assert.equal(traced(...tuple), expected, 'Instrumented property disagrees at example ' + index);
    } finally {
        active = null;
    }

    records.push({index, trace});
    events += trace.length;
    for (let i = 0; i < trace.length; ++i) {
        hitSet.add(trace[i]);
        if (i === 0) continue;
        const from = trace[i - 1];
        const to = trace[i];
        pairMap.set(from + ',' + to, [from, to]);
        transitions++;
    }
}

const hits = [...hitSet];
const pairs = [...pairMap.values()];
const count = records.length;
const profile = {sha256, mode, count, inputHash, sites, pairs, hits};
const payload = JSON.stringify(profile) + '\n';
const stats = {
    events, transitions, distinctSites: sites.length, distinctHits: hits.length, distinctPairs: pairs.length,
    setupMillis: ready - started, replayMillis: performance.now() - ready,
};
const evidence = {
    sha256, mode, count, inputHash, requestSha256: sha(requestBytes), profileSha256: sha(payload),
    tracerSha256: sha(fs.readFileSync(__filename)), node: process.version, typescript: ts.version, stats, records,
};
assert(!fs.existsSync(traceFile), 'Output file already exists');
fs.writeFileSync(traceFile + '.events.json', JSON.stringify(evidence) + '\n', {flag: 'wx'});
fs.writeFileSync(traceFile, payload, {flag: 'wx'});
console.log(JSON.stringify({mode, count, inputHash, ...stats}));
