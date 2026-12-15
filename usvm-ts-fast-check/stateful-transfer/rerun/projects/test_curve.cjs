// Run the embedded view offline and independently tally each scope at boundary counts.
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const read = name => fs.readFileSync(path.join(process.argv[2], name), 'utf8');
const source = read('curve.html');
const data = JSON.parse(read('discovery.json'));
const controls = {};
function lookup(id) {
    assert(source.includes('id="' + id + '"'));
    controls[id] ??= {value: '', addEventListener(name, fn) { this[name] = fn; }};
    return controls[id];
}
lookup('scope').value = 'all';
lookup('metric').value = 'coverage';
const context = vm.createContext({document: {getElementById: lookup}});
vm.runInContext(source.split('<script>')[1].split('</script>')[0], context, {timeout: 5000});
assert.equal(lookup('plus').textContent, 95);
assert.equal(lookup('minus').textContent, 0);

let checked = 0;
for (const [key, scope] of Object.entries(data.scopes)) {
    const members = data.observations.filter(r => key === 'all' || r.cohort === key || r[key] === true);
    assert.equal(members.length, scope.n);
    lookup('scope').value = key;
    for (const n of [1, 100, 160, 731, 100000, 1000000, scope.maximum, scope.matchCount - 1,
                     scope.matchCount, scope.fullSet, scope.allTargets]) {
        lookup('count').value = n;
        const v = lookup('scope').change();
        const p = members.flatMap(r => [...r.common, ...r.directOnly]).filter(i => i <= n).length;
        const g = members.flatMap(r => r.common).length;
        const both = members.flatMap(r => r.common).filter(i => i <= n).length;
        const hit = members.filter(r => r.target !== null && r.target <= n).length;

        assert.equal(v.G, g);
        assert.equal(v.P, p);
        assert.equal(v.targets, hit);
        assert.equal(lookup('plus').textContent, g - both);
        assert.equal(lookup('minus').textContent, p - both);
        assert.equal(p >= g, n >= scope.matchCount);
        assert.equal(g === both, n >= scope.fullSet);
        assert.equal(hit === scope.targets, n >= scope.allTargets);
        for (const mode of ['targets','coverage']) {
            lookup('metric').value = mode;
            lookup('metric').change();
            assert(!/NaN|undefined|Infinity/.test(lookup('plot').innerHTML));
        }
        checked++;
    }
}
lookup('scale').value = 0;
lookup('scale').input();
assert.equal(lookup('count').value, 1);
lookup('thresholds').click({target: {dataset: {n:'160'}}});
assert.equal(lookup('count').value, 160);
console.log('Verified', checked, 'independent scope/count comparisons, both charts and controls');
