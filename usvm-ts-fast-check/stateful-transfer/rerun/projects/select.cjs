// Pre-measurement filter: pick the first reachable nonconstant branch in source order.
// Probes are held by the external observer. Neither engine receives them.
'use strict';
const path=require('node:path');
const fs=require('node:fs');
const crypto=require('node:crypto');
const vm=require('node:vm');
const [inventory,adapter,old,output,primary]=process.argv.slice(2);
const ts=require(path.join(adapter,'node_modules/typescript'));
const read=p=>JSON.parse(fs.readFileSync(p));
const hash=s=>crypto.createHash('sha256').update(s).digest('hex');
const save=(p,x)=>fs.writeFileSync(p,JSON.stringify(x,null,2)+'\n',{flag:'wx'});
const alphabet=['','a','A','b','0','42','-1','ab','abc','a.b','a/b','/','a/',' ','1.5','xx'];
// Supplement only. Exercise units, names, colors, type names and markup on the new subjects.
if (primary) alphabet.push('A B','A B C','0rem','1em','10px','2ms','50%','#abc','ffffff','#12ab34',
                           'int','uint','center','start','UTC','<html>');
const former=['manifest','panel/selection','coords/selection'].flatMap(name=>read(path.join(old,'observer',name+'.json')));
const exclude=new Set(former.map(r=>r.project.toLowerCase()));
const subjects=path.join(output,'subjects');
for(const dir of fs.readdirSync(subjects)) exclude.add(read(path.join(subjects,dir,'case.json')).project.toLowerCase());

function inspectSubject(row){
  const {params,types,body}=row;
  const signature=params.map((name,i)=>name+': '+types[i]).join(', ');
  const module='subject.ts';
  const src='export function subject('+signature+') '+body+'\n';
  const sf=ts.createSourceFile(module,src,ts.ScriptTarget.Latest,true);
  if (sf.parseDiagnostics.length || sf.statements.length!==1) throw Error('invalid standalone syntax');
  const fn=sf.statements[0];
  if (fn.body.getText(sf)!==body || hash(body)!==row.bodyHash) throw Error('changed body');
  const inputs=types.map((t,i)=>({name:'x'+i,domain:{kind:'integer',min:t==='number'?-1000000:0,
    max:t==='number'?1000000:t==='boolean'?1:alphabet.length-1}}));
  const vars=inputs.map(({name})=>name+': number').join(', ');
  const decoded=types.map((t,i)=>t==='number'?'x'+i:t==='boolean'?'x'+i+' === 1':'words[x'+i+']');
  const prep=types.includes('string')?'    const words = '+JSON.stringify(alphabet)+';\n':'';
  const caller='import { subject } from "./subject";\n\nexport function property('+vars+'): boolean {\n'+prep+
    '    subject('+decoded.join(', ')+');\n    return true;\n}\n\nexport function checkResult(result: boolean): boolean {\n    return result;\n}\n';
  const choices=[], constants=new Set([-1000000,-1024,-10,-2,-1,0,1,2,3,9,10,12,16,32,64,100,255,1024,1000000]);
  function walk(n){
    if (ts.isNumericLiteral(n)){
      const v=Number(n.text);
      if (Number.isSafeInteger(v)&&v<=1000000) for(const x of [v,-v,v-1,v+1]) if(Math.abs(x)<=1000000)constants.add(x);
    }
    if (ts.isIfStatement(n)){
      const branch=n.thenStatement;
      const stmt=ts.isBlock(branch)?branch.statements[0]:branch;
      if(stmt && !ts.isEmptyStatement(stmt)){
        const start=stmt.getStart(sf);
        choices.push({start,end:stmt.end,line:sf.getLineAndCharacterOfPosition(start).line+1,
          text:stmt.getText(sf),module,plain:ts.isBlock(branch)});
      }
    }
    ts.forEachChild(n,walk);
  }
  walk(fn.body);
  if(!choices.length) throw Error('empty branches');
  const edits=[];
  choices.forEach((sel,index)=>{
    edits.push([sel.start,(sel.plain?'':'{')+'__visits['+index+']=true; ']);
    if(!sel.plain)edits.push([sel.end,'}']);
  });
  let marked=src;
  for(const [p,v] of edits.sort((a,b)=>b[0]-a[0])) marked=marked.slice(0,p)+v+marked.slice(p);
  const numeric=[...constants];
  const probes=[];
  for (let i=0;i<Math.max(...[numeric.length,alphabet.length]);i++) {
    probes.push(types.map(t=>t==='string'?i%alphabet.length:t==='boolean'?i%2:numeric[i%numeric.length]));
  }
  for (const d of [0,1,2]) {
    for(let i=0;i<types.length;i++){
      for(const v of types[i]==='number'?numeric:types[i]==='boolean'?[0,1]:alphabet.keys()){
        probes.push(types.map((t,k)=>k===i?v:t==='boolean'?d%2:d));
      }
    }
  }
  for(let i=0;i<128;i++){
    const h=crypto.createHash('sha256').update('probe/'+i).digest();
    probes.push(types.map((t,j)=>t==='number'?numeric[h[j]%numeric.length]:t==='boolean'?h[j]%2:h[j]%alphabet.length));
  }
  const text=marked.replace('export function subject','function subject')+'\n'+
    caller.slice(caller.indexOf('export function property')).replaceAll('export function','function')+
    '\nlet __visits; const outputs=[]; for (const xs of __inputs) {__visits=[];property(...xs); outputs.push(__visits);}\noutputs;';
  const program=ts.transpileModule(text,{reportDiagnostics:true,compilerOptions:{target:ts.ScriptTarget.ES2022}});
  if(program.diagnostics.length) throw Error('transpile');
  const events=vm.runInNewContext(program.outputText,{__inputs:probes},{timeout:300,codeGeneration:{strings:false,wasm:false}});
  for(const [index,candidate] of choices.entries()){
    const yes=events.findIndex(xs=>xs[index]);
    const no=events.findIndex(xs=>!xs[index]);
    if(yes===-1||no===-1)continue;
    const {plain,...target}=candidate;
    const term='fn-'+row.project.replace(/[^a-zA-Z0-9]+/g,'-').toLowerCase();
    const property={id:'coverage.'+term,inputs,predicate:{exportName:'property',module:'property.ts'}};
    const pins={'property.ts':hash(caller),'subject.ts':hash(src)};
    const {body:omitted,...metadata}=row;
    const info={term,project:row.project,revision:row.package+'@'+row.version,kind:types.every(t=>t==='number')?'numeric':'encoded',
      property,pins,target,witness:probes[yes],negative:probes[no],origin:metadata,
      note:'Coverage only. Exact body of '+row.name+' in a standalone typed function; the caller ignores its return value.'};
    return {info,src,caller};
  }
  throw Error('no varying then-statement on observer probes');
}

function rank(item){
  return [Number(item.types.includes('string')),Number(item.types.includes('boolean')),
    -Number(item.types.length>1),-item.conditions,item.tokenHash,item.file,item.start];
}
function compare(a,b){
  const x=rank(a),y=rank(b);
  for(let i=0;i<x.length;i++) if(x[i]!==y[i])return x[i]<y[i]?-1:1;
  return 0;
}
const groups=new Map(), rejected=[], accepted=[],seen=new Set();
if (primary) {
  for (const row of read(path.join(primary,'families.json')).rows) exclude.add(row.project);
  for (const row of read(path.join(primary,'selection.json')).accepted) seen.add(row.tokenHash);
}
for(const line of fs.readFileSync(inventory,'utf8').trimEnd().split('\n')){
  const r=JSON.parse(line);
  const name=r.project.toLowerCase();
  if (!groups.has(name))groups.set(name,[]);
  groups.get(name).push(r);
}
for(const name of [...groups.keys()].sort()){
  if(exclude.has(name)){rejected.push({project:name,reason:'prior project or complete module'});continue;}
  for(const item of groups.get(name).sort(compare)){
    const reject=reason=>rejected.push({project:name,bodyHash:item.bodyHash,name:item.name,reason});
    const outOfScope=primary && /Auth|LicenseKey|Mfa|Gateway|KeyType|Sql|TableName|ConnectUrl|UserAgent|StackLine|padGroup/.test(item.name);
    if(outOfScope){reject('outside supplementary formatting scope');continue;}
    if(item.license==='unknown'){reject('unknown license');continue;}
    if(seen.has(item.tokenHash)){reject('duplicate token sequence');continue;}
    if(/isDangerous|matchesHost|appendSqlComment|appendQueryString|stripLeadingHashOrQuery/.test(item.name)){
      reject('outside arithmetic and formatting scope');continue;
    }
    let selected;
    try {selected=inspectSubject(item);}
    catch(e){reject(String(e.message).slice(0,160));continue;}
    const {info,src,caller}=selected;
    const dir=path.join(subjects,info.term);
    fs.mkdirSync(dir);
    fs.mkdirSync(path.join(dir,'source'));
    save(path.join(dir,'case.json'),info);
    fs.writeFileSync(path.join(dir,'source/subject.ts'),src);
    fs.writeFileSync(path.join(dir,'source/property.ts'),caller);
    seen.add(item.tokenHash);
    accepted.push({term:info.term,project:name,name:item.name,tokenHash:item.tokenHash,kind:info.kind});
    break;
  }
}
save(path.join(output,'selection.json'),{ts:ts.version,alphabet,projects:groups.size,accepted,rejected});
console.log('Numeric',accepted.filter(r=>r.kind==='numeric').length,'encoded',accepted.filter(r=>r.kind==='encoded').length,
  'total',accepted.length,'of',groups.size);
