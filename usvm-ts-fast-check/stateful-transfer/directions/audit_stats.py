"""Secondary checks for source-level coverage, paired timings, and corpus transfer."""
import csv
import json
import sys
import statistics as stat
from pathlib import Path

root = Path(sys.argv[1])
data = json.loads((root / "measurements.json").read_text())
primary = [r for r in data["runs"] if r["name"] != "control"]


def table(name):
    with (root / name).open() as f:
        return [row for row in csv.DictReader(f) if row['name'] != 'control']


def combined(rows):
    mask = 0
    for row in rows:
        mask |= row["mask"]
    return bin(mask).count("1"), len({r['mask'] for r in rows})


for arm in ("P", "F", "S", "PS", "G"):
    subset = [run for run in primary if run["arm"] == arm]
    count = sum(r.get("calls", 0) for r in subset)
    groups = {}
    for run in subset:
        groups.setdefault(run['name'], []).extend(run['rows'])
    print(arm, 'pooled by program', {n: combined(rows) for n, rows in groups.items()}, 'concrete inputs', count)

timing = table('timing.csv')
for left, right in [('PS', 'S'), ('G', 'PS'), ('G', 'S')]:
    for mode in ['primary', 'without_flags', 'recheck']:
        pairs = []
        for x in timing:
            if x['arm'] != left:
                continue
            match = [y for y in timing if y['arm'] == right and x['name'] == y['name'] and x['seed'] == y['seed']]
            assert len(match) == 1
            y = match[0]
            if x['error'] and mode == 'recheck':
                x = next(r for r in timing if r['arm'] == 'recheck')
                assert (x['name'], x['seed']) == (y['name'], y['seed'])
            busy = 'True' in [x['busy'], y['busy']]
            if x['error'] or (mode == 'without_flags' and busy):
                continue
            pairs.append((x, y))
        for key in ['t50', 't100', 'false', 'official']:
            differences = [float(x[key]) - float(y[key]) for x, y in pairs]
            print(left, right, mode, key, len(differences), 'median/earlier',
                  round(stat.median(differences), 2), sum(d < 0 for d in differences))

for arm in ['fresh', 'extra_PBT', 'first_USVM']:
    subset = [r for r in table('partial.csv') if r['arm'] == arm]
    totals = {k: sum(int(r[k]) for r in subset) for k in list(subset[0])[3:-1]}
    print('partial', arm, totals, 'charged ms', round(stat.median(float(r['charged_ms']) for r in subset), 2))
for arm in ['F', 'holds', 'seeded']:
    subset = [r for r in table('reverse.csv') if r['arm'] == arm and r['new_false_ms']]
    distinct = {(r['name'], r['new_example']) for r in subset}
    print('reverse', arm, 'first hits', len(subset), 'distinct', len(distinct))
    if subset:
        print('including S', round(stat.median(float(r['including_S_ms']) for r in subset), 2))
for file in ['verified.json', 'partial-audit.json']:
    report = json.loads((root / file).read_text())
    assert report['ok'] and not report['errors']
    panel = 'concrete' if file == 'verified.json' else 'partial'
    recipe = json.loads((root / panel / 'plan.json').read_text())
    assert len(report['runs']) == report['checked'] == len(recipe['jobs'])
    for run, job in zip(report['runs'], recipe['jobs']):
        assert all(run[k] == job[k] for k in ['name', 'seed', 'arm'])
        where = root / panel / run['name'] / str(run['seed']) / run['arm']
        raw = json.loads((where / 'result.json').read_text())
        assert all(raw[k] == run[k] for k in ['rows', 'phases', 'initial', 'calls', 'saturated'])
    print(panel, 'verified calls', report['calls'])
