// Check the rendered controls against separately aggregated metrics.
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const base = process.argv[2];
const read = name => fs.readFileSync(path.join(base, name), 'utf8');
const html = read('coverage.html');
const metrics = JSON.parse(read('metrics.json'));
const data = JSON.parse(read('coverage.json'));
const elements = new Map();
function lookup(id) {
  assert(html.includes('id="' + id + '"'));
  if (!elements.has(id)) {
    elements.set(id, {value:'',innerHTML:'',addEventListener(type, callback){this[type]=callback;}});
  }
  return elements.get(id);
}
const context = vm.createContext({document:{getElementById:lookup}});
const code = html.split('<script>')[1].split('</script>')[0];
Object.entries({panel:'main',mode:'paired',baseline:'P',filter:'all'}).forEach(([k,v])=>{lookup(k).value=v;});
vm.runInContext(code, context, {timeout:5000});

function check(sample, baseline) {
  lookup('baseline').value=baseline;
  const {m,n}=lookup('baseline').input();
  assert.equal(n,sample.projects);
  assert.equal(m.possible,sample.denominator);
  assert.equal(m.targets,sample.targets);
  for(const arm of ['P100','P160','P','U','S','G','union']){
    assert.equal(m.covered[arm],sample.arms[arm].total);
    assert.equal(m.hits[arm],sample.arms[arm].targets);
  }
  assert.equal(m.plus,sample.pairs['G-'+baseline].added);
  assert.equal(m.minus,sample.pairs['G-'+baseline].missed);
  assert.equal(lookup('matrix').innerHTML.split('</tr>').length-1,n);
}

for(const [panel, stats] of Object.entries(metrics)){
  lookup('panel').value=panel;
  for(const [mode, field] of [['paired','main'],['pooled','pooled']]){
    lookup('filter').value='all';
    lookup('mode').value=mode;
    for(const arm of ['P100','P160','P','U','S','union'])check(stats[field],arm);
  }
  lookup('mode').value='paired';
  for(const [selector,key] of [['strict','strict'],['large','large'],['reviewed','reviewed'],['complex','multiIf'],
                              ['hint','hint'],['noEngineFailure','noEngineFailure'],['withUnknown','withUnknown']]){
    if(!stats.subsets[key].n)continue;
    lookup('filter').value=selector;
    check(stats.subsets[key],'P');
  }
}
lookup('panel').value='all';
lookup('filter').value='all';
assert.equal(lookup('panel').input().n,data.length);
lookup('search').value='NO SUCH PROJECT';
assert.equal(lookup('search').input().n,0);
lookup('search').value=data[0].project.toUpperCase();
assert(lookup('search').input().n>=1);
assert(lookup('matrix').innerHTML.includes(data[0].project));
console.log('Verified charts, controls, table and search for',data.length,'projects');
