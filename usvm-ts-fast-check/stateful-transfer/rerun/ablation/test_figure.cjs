// Smoke test the standalone report's interactions and cross-check the displayed counts.
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');

const base = process.argv[2];
const html = fs.readFileSync(path.join(base, 'coverage.html'), 'utf8');
const summary = JSON.parse(fs.readFileSync(path.join(base, 'results.json')));
const elements = new Map();
function lookup(id) {
  if (!elements.has(id)) {
    elements.set(id, {
      value: '', checked: false, innerHTML: '', textContent: '',
      setAttribute(name, val) { this[name] = val; },
    });
  }
  return elements.get(id);
}

lookup('panel').value = 'ten';
lookup('time').value = 18000;
const context = vm.createContext({document: {getElementById: lookup}});
const script = html.split('<script>')[1].split('</script>')[0];
vm.runInContext(script, context, {timeout: 3000});

function checkTable(panel, field) {
  const table = lookup('matrix').innerHTML.split('</tr>').filter(Boolean);
  const arms = panel === 'ten' ? 'PUSG' : 'PUSFG';
  assert.equal(table.length, arms.length);
  for (const [i, key] of [...arms].entries()) {
    const values = [...table[i].matchAll(/<td>(.*?)<\/td>/g)].map(parts => parts[1].replace(/\s/g, ''));
    const row = summary[panel][field].coverage[key];
    assert.equal(values[0], row.observations + '/' + row.possible);
    assert.equal(values[2], row.unique + '/' + row.denominator);
    assert.equal(values[3], row.hits + '/' + row.n);
  }
}

for (const panel of ['ten', 'eight']) {
  lookup('panel').value = panel;
  lookup('panel').onchange();
  checkTable(panel, 'all');
  lookup('strict').checked = true;
  lookup('strict').onchange();
  checkTable(panel, 'strict');

  lookup('time').value = 0;
  lookup('time').oninput();
  assert.ok(lookup('matrix').innerHTML.includes('<td>0 / '));
  lookup('time').value = 18000;
  lookup('strict').checked = false;
  lookup('strict').onchange();
  lookup('delay').checked = true;
  lookup('delay').onchange();
  lookup('targets').onclick();
  assert.equal(lookup('targets')['aria-pressed'], 'true');
  lookup('outcomes').onclick();
  lookup('delay').checked = false;
  lookup('delay').onchange();

  const names = vm.runInContext('[...new Set(cases.map(c=>c.P.term))]', context);
  for (const term of names) {
    lookup('term').value = term;
    lookup('term').onchange();
    assert.equal(lookup('details').innerHTML.split('<h4>').length, 4);
    assert.ok(lookup('details').innerHTML.includes(term));
    assert.ok(!lookup('details').innerHTML.includes('undefined'));
  }
  lookup('term').value = '';
  console.log(panel, names.length, 'programs, totals and interactive filters checked');
}
