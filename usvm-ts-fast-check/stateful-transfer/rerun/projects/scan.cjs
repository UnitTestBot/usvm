// Static selection of closed scalar TS bodies. No imports or package initialization.
'use strict';
const fs = require('node:fs');
const readline = require('node:readline');
const crypto = require('node:crypto');
const path = require('node:path');
const [source, adapter, dest, excludedFile] = process.argv.slice(2);
const supplement = Boolean(excludedFile);
const exclude = new Set(supplement ? JSON.parse(fs.readFileSync(excludedFile)) : []);
const ts = require(path.join(adapter, 'node_modules/typescript'));
const hash = s => crypto.createHash('sha256').update(s).digest('hex');
const K = ts.SyntaxKind;
const globals = new Set(['Math','Number','Boolean','String','undefined','isFinite','isNaN','NaN','Infinity']);
const calls = new Set(['isFinite','isInteger','isSafeInteger','isNaN','abs','min','max','round','trunc','ceil','floor',
  'pow','log','log10','log2','sin','cos','sqrt','cbrt','hypot','tan','atan2','exp','asin','acos','atan','sign',
  'toString','toFixed','charAt','charCodeAt','indexOf','lastIndexOf','slice','substring','substr','includes',
  'startsWith','endsWith','toLowerCase','toUpperCase','trim','fromCharCode','padStart','padEnd']);
const members = new Set([...calls,'length','PI','E','LN2','LN10','EPSILON','MAX_SAFE_INTEGER','MIN_SAFE_INTEGER']);
const forbidden = new Set([K.ThisKeyword,K.SuperKeyword,K.ForStatement,K.ForInStatement,K.ForOfStatement,K.WhileStatement,
  K.DoStatement,K.ThrowStatement,K.TryStatement,K.AwaitExpression,K.YieldExpression,K.TaggedTemplateExpression,
  K.DeleteExpression,K.NewExpression,K.FunctionExpression,K.FunctionDeclaration,K.ArrowFunction,K.ClassExpression,
  K.ClassDeclaration,K.WithStatement,K.RegularExpressionLiteral,K.ObjectLiteralExpression,K.ImportKeyword,
  K.ElementAccessExpression,K.SpreadElement,K.SpreadAssignment,K.DebuggerStatement,K.JsxElement,K.BigIntLiteral]);
if (supplement) {
  forbidden.delete(K.ElementAccessExpression);
  forbidden.delete(K.ObjectLiteralExpression);
  forbidden.add(K.MethodDeclaration);
  forbidden.add(K.GetAccessor);
  forbidden.add(K.SetAccessor);
  forbidden.add(K.ComputedPropertyName);
  for (const op of ['hypot','sinh','cosh','tanh','clz32','imul','expm1','fround','log1p','parseInt','parseFloat',
                    'trimStart','trimEnd','at','codePointAt','split','join','reverse','normalize']) {
    members.add(op);
    calls.add(op);
  }
  for (const scalar of ['parseFloat','parseInt']) globals.add(scalar);
}

function supplementType(parameter, type) {
  if (!type && parameter.initializer) {
    if (ts.isStringLiteral(parameter.initializer)) return 'string';
    if ([K.TrueKeyword, K.FalseKeyword].includes(parameter.initializer.kind)) return 'boolean';
  }
  const options = (type || '').split('|').map(s => s.trim());
  return ['number','string','boolean'].find(primitive => options.includes(primitive));
}
const counts = {};
const bump = tag => {counts[tag] = (counts[tag]||0)+1;};
const projects = new Set();
function visit(n,f) {
  f(n);
  ts.forEachChild(n,k=>{visit(k,f);});
}

function screen(fn, sf, meta) {
  if (fn.parameters.length < 1 || fn.parameters.length > 5 || fn.typeParameters || fn.asteriskToken) return;
  if (fn.body.end-fn.body.pos > 2400 || !ts.isBlock(fn.body)) return;
  const name = (fn.name || fn.parent.name)?.getText(sf);
  if (!name || !/^[a-zA-Z_]\w*$/.test(name)) return;
  const types = [], params = [];
  for (const p of fn.parameters) {
    if (!ts.isIdentifier(p.name) || p.dotDotDotToken || p.decorators || p.modifiers) return;
    let kind = p.type?.getText(sf);
    if (!kind && p.initializer && ts.isNumericLiteral(p.initializer)) kind='number';
    if (supplement) kind = supplementType(p,kind);
    if (kind !== 'number' && kind !== 'boolean' && kind !== 'string') return;
    types.push(kind);
    params.push(p.name.text);
  }
  const names = new Set(params);
  let allowed = true, conditions = 0, equalities = 0, returns=0;
  const used = new Set();
  visit(fn.body,n=>{
    if (forbidden.has(n.kind)) allowed=false;
    if (supplement && ts.isElementAccessExpression(n)) {
      const key = n.argumentExpression;
      const numericIndex = ts.isNumericLiteral(key) || (ts.isIdentifier(key) && types[params.indexOf(key.text)] === 'number');
      if (!numericIndex) allowed=false;
    }
    if (ts.isIfStatement(n)) {
      ++conditions;
      if (/===|==|!==|!=/.test(n.expression.getText(sf))) ++equalities;
    }
    if (ts.isReturnStatement(n) && n.expression) ++returns;
    if (ts.isVariableDeclaration(n)) {
      if (!ts.isIdentifier(n.name)) allowed=false;
      else names.add(n.name.text);
    }
    if (ts.isIdentifier(n)) {
      if (supplement && ts.isPropertyAssignment(n.parent) && n.parent.name === n) return;
      if (ts.isPropertyAccessExpression(n.parent) && n.parent.name===n) {
        if (!members.has(n.text)) allowed=false;
      } else used.add(n.text);
    }
    if (ts.isCallExpression(n)) {
      const op=n.expression;
      const scalar=ts.isIdentifier(op) && ['Number','Boolean','String','isFinite','isNaN'].includes(op.text);
      const simple=ts.isPropertyAccessExpression(op) && calls.has(op.name.text);
      const parser=supplement && ts.isIdentifier(op) && ['parseInt','parseFloat'].includes(op.text);
      if (!scalar && !simple && !parser) allowed=false;
    }
    if (ts.isBinaryExpression(n) && ts.isAssignmentOperator(n.operatorToken.kind)) {
      if (!ts.isIdentifier(n.left) || !names.has(n.left.text)) allowed=false;
    }
    if (ts.isPostfixUnaryExpression(n)||ts.isPrefixUnaryExpression(n)) {
      if ([K.PlusPlusToken,K.MinusMinusToken].includes(n.operator)&&!ts.isIdentifier(n.operand)) allowed=false;
    }
  });
  if (!allowed || !conditions || !returns || conditions>15) return;
  const unknown=[...used].filter(x=>!names.has(x)&&!globals.has(x));
  if (unknown.length || [...names].some(x=>globals.has(x))) return;
  const body=fn.body.getText(sf);
  if (/\.pad(Start|End)\s*\(|\.repeat\s*\(|\.toFixed\s*\([^0-9)]|@ts-|sourceMappingURL/.test(body)) return;
  if (types.includes('string') && types.length > 4) return;
  const tokens=ts.createScanner(ts.ScriptTarget.Latest,true,ts.LanguageVariant.Standard,body);
  const pieces=[];
  while(tokens.scan()!==K.EndOfFileToken) pieces.push(tokens.getTokenText());
  const form=ts.isMethodDeclaration(fn)?'method':ts.isArrowFunction(fn)?'arrow':'function';
  const item={...meta, name, form, params, types, returnType:fn.type?.getText(sf), body, bodyHash:hash(body),
    tokenHash:hash(JSON.stringify(pieces)), start:fn.body.getStart(sf), end:fn.body.end,
    line:sf.getLineAndCharacterOfPosition(fn.body.getStart(sf)).line+1,conditions,equalities};
  fs.writeSync(out,JSON.stringify(item)+'\n');
  bump('eligible');
}
const out=fs.openSync(dest,'wx');
async function run(){
  const seen=new Set();
  for await (const line of readline.createInterface({input:fs.createReadStream(source),crlfDelay:Infinity})){
    const {text,...meta} = JSON.parse(line);
    if (hash(text)!==meta.sha256) throw Error('source hash mismatch');
    if (exclude.has(meta.project.toLowerCase())) continue;
    projects.add(meta.project);
    const id=meta.project+'/'+meta.sha256;
    if (seen.has(id)) continue;
    seen.add(id);
    bump('files');
    if (!/\bif\s*\(/.test(text) || !/\b(number|boolean|string)\b/.test(text)) continue;
    if (/\/(__tests__|tests?|spec|fixtures?|examples?|benchmarks?)\/|\.spec\.ts$|\.test\.ts$/i.test(meta.file)) continue;
    const sf=ts.createSourceFile('entry.ts',text,ts.ScriptTarget.Latest,true);
    if (sf.parseDiagnostics.length) {bump('invalid');continue;}
    visit(sf,n=>{
      if ((ts.isFunctionDeclaration(n)||ts.isMethodDeclaration(n)||ts.isArrowFunction(n)||ts.isFunctionExpression(n))&&n.body)
        screen(n,sf,meta);
    });
  }
  fs.closeSync(out);
  console.log({projects:projects.size,...counts});
}
run().catch(e=>{console.error(e);process.exitCode=1;});
