"""Use only timed first occurrences, plus a record for every failed attempt."""
import csv
import json
import math
import sys
from pathlib import Path
from statistics import median

root = Path(sys.argv[1])
data = json.loads((root / 'measurements.json').read_text())
horizon = data['budget']
checkpoints = data['checkpoints']
arms = ['P', 'F', 'S', 'PS', 'G']
cohorts = ['hard', 'control', 'all']
runs = {(r['name'], r['seed'], r['arm']): r for r in data['runs']}
assert len(runs) == len(data['runs'])
keys = sorted({(name, seed) for name, seed, arm in runs})


def save(file, rows):
    with (root / file).open('w', newline='') as out:
        writer = csv.DictWriter(out, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)


def cohort(group):
    return [(n, s) for n, s in keys if group == 'all' or (group == 'control') == (n == 'control')]


def shape(rows):
    return {r['mask'] for r in rows}


def edges(rows):
    mask = 0
    for row in rows:
        mask |= row['mask']
    return {i for i in range(mask.bit_length()) if mask & (1 << i)}


def first_false(rows):
    return min((r['ms'] for r in rows if not r['value']), default=None)


def timed(run):
    name = run['name']
    possible = 2 * data['total'][name]
    rows = sorted(run['rows'], key=lambda r: r['ms'])
    result = dict(name=name, seed=run['seed'], arm=run['arm'], error=run.get('error', ''),
                  busy=run.get('busy'), wall=run['wall'], branches=possible, patterns=possible // 2,
                  inputs=run.get('calls'), prefix=run.get('pbt'), symbolic=run.get('symbolic'),
                  feedback=run.get('evidence'), reroutes=run.get('reroutes'))
    first = {}
    paths = {}
    for event in rows:
        for bit in edges([event]):
            first.setdefault(bit, event['ms'])
        paths.setdefault(event['mask'], event['ms'])
    assert all(0 <= t <= horizon for t in first.values())
    assert len(first) <= possible and len(paths) <= possible // 2
    result['outcomes'] = len(first)
    result['combinations'] = len(paths)
    result['auc'] = math.fsum(horizon - t for t in first.values()) / (horizon * possible)
    result['first'] = min(first.values(), default=None)
    for pct in (50, 75, 100):
        k = (possible * pct + 99) // 100
        result['t' + str(pct)] = sorted(first.values())[k-1] if k <= len(first) else None
    result['all_patterns'] = max(paths.values()) if len(paths) == possible // 2 else None
    result['false'] = first_false(rows)
    result['official'] = run.get('official')
    for t in checkpoints:
        result['by_' + str(t)] = sum(ms <= t for ms in first.values())
    return result


stats = {k: timed(r) for k, r in runs.items() if k[2] in arms + ['retry', 'recheck']}
save('timing.csv', list(stats.values()))
metrics = ['first', 't50', 't75', 't100', 'all_patterns', 'false', 'official']
summary, comparison, reverse = [], [], []
for group in cohorts:
    pairs = cohort(group)
    for arm in arms:
        trials = [stats[n, s, arm] for n, s in pairs]
        row = dict(group=group, arm=arm, n=len(trials), failed=sum(bool(r['error']) for r in trials))
        for key in ['branches', 'outcomes', 'patterns', 'combinations'] + ['by_' + str(t) for t in checkpoints]:
            row[key] = sum(t[key] for t in trials)
        row['auc_pct'] = round(100 * math.fsum(t['auc'] for t in trials) / len(trials), 3)
        for metric in metrics:
            found = [t[metric] for t in trials if t[metric] is not None]
            row[metric + '_n'] = len(found)
            row[metric + '_median_ms'] = round(median(found), 2) if found else None
        summary.append(row)
    for left, right in [('PS', 'S'), ('G', 'PS'), ('G', 'S'), ('S', 'F'), ('PS', 'F'), ('F', 'P')]:
        both = [(stats[n, s, left], stats[n, s, right]) for n, s in pairs]
        for metric in metrics:
            diffs = [(a[metric], b[metric]) for a, b in both if a[metric] is not None and b[metric] is not None]
            if not diffs:
                continue
            smaller = sum(a < b for a, b in diffs)
            larger = sum(a > b for a, b in diffs)
            comparison.append(dict(group=group, left=left, right=right, metric=metric, pairs=len(diffs),
                                   earlier=smaller, equal=len(diffs)-smaller-larger, later=larger,
                                   delta_ms=round(median(a-b for a, b in diffs), 2),
                                   relative_pct=round(median(100*(a/b-1) for a, b in diffs), 2)))

for name, seed in keys:
    donor = runs[name, seed, 'S']
    for arm in ['F', 'holds', 'seeded']:
        run = runs[name, seed, arm]
        rows = [r for r in run['rows'] if r['ms'] <= 2000]
        start = [r for r in rows if r['phase'] in ['prefix', 'replay']]
        mutations = [r for r in rows if r['phase'] == 'mutation']
        new = first_false(mutations)
        first = next((r for r in mutations if not r['value']), None)
        reverse.append(dict(name=name, seed=seed, arm=arm, branches=2*data['total'][name],
                            initial=len(edges(start)), total=len(edges(rows)), generated=len(edges(mutations)),
                            added=len(edges(mutations) - edges(start)), after_S=len(edges(rows) - edges(donor['rows'])),
                            combinations=len(shape(rows)), generated_patterns=len(shape(mutations)),
                            new_patterns=len(shape(mutations) - shape(start)), has_answer=first_false(start) is not None,
                            new_false_ms=new, including_S_ms=donor['wall'] + new if new else None,
                            new_example=json.dumps(first['args']) if first else None))
save('summary.csv', summary)
save('differences.csv', comparison)
save('reverse.csv', reverse)

for row in summary:
    print(row['group'], row['arm'], row['outcomes'], row['combinations'], row['auc_pct'],
          *[(row[k + '_n'], row[k + '_median_ms']) for k in metrics])
for group in cohorts:
    for arm in ['F', 'holds', 'seeded']:
        subset = [r for r in reverse if r['arm'] == arm and (r['name'], r['seed']) in cohort(group)]
        hits = [r['new_false_ms'] for r in subset if r['new_false_ms'] is not None]
        print('reverse', group, arm, {k: sum(r[k] for r in subset) for k in
              ['initial', 'total', 'generated', 'added', 'after_S', 'combinations', 'generated_patterns', 'new_patterns']},
              len(hits), round(median(hits), 2) if hits else None)
