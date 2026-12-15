"""Score matched USVM searches by independently replayed outcomes, never by IR marks."""
import argparse
from collections import Counter, defaultdict
import csv
import hashlib
import json
from pathlib import Path
import statistics as stats

PRIMARY = ['NEAR', 'FOCUS', 'NURS', 'DFS', 'MIX', 'BFS', 'RANDOM', 'STOP', 'CUT']
EXTRA = ['BLIND', 'STATIC', 'CROSS', 'DIST']


def write(directory, name, rows):
    with (directory / name).open('w', newline='', encoding='utf-8') as stream:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)


def read_jsonl(path):
    return [json.loads(line) for line in path.read_text().splitlines()]


def first_steps(run, checked):
    events = run['events']
    assert len(events) == len(checked['events'])
    seen = set(checked['initial'])
    first = {}
    witness = None
    last = 0
    for raw, native in zip(events, checked['events']):
        step = raw['step']
        assert last <= step <= run['steps'] and step > 0
        assert raw['args'] == native['inputs']
        assert raw['outcome'] == ('HOLDS' if native.get('value', True) else 'FALSE')
        delta = set(native['branches']) - seen
        assert delta == set(native['added'])
        for edge in delta:
            first[edge] = step
        seen.update(delta)
        if not native.get('value', True) and witness is None:
            witness = step
        last = step

    assert seen == set(checked['branches']) and set(first) == set(checked['added'])
    return first, witness


def row(run, checked, protocol):
    term, seed, arm = (run[key] for key in ['term', 'seed', 'arm'])
    assert (term, seed, arm) == (checked['term'], checked['seed'], checked['arm'])
    assert run['stepLimit'] == protocol['cap'] and run['steps'] <= run['stepLimit']
    solver = run['solver']
    assert solver['backend'] == 'YICES' and solver['timeoutMillis'] == 250
    assert solver['symbolicTimeoutMillis'] == 60000 and solver['useSoftConstraints']
    assert run['omitted'] == 0
    first, witness = first_steps(run, checked)
    ref = protocol['targets'].get(f'{term}:{seed}')
    if ref is None:
        panel = 'easy' if term == 'control' else 'hard'
        target = set()
    else:
        panel = 'real'
        assert set(ref['initial']) == set(checked['initial'])
        target = set(ref['target'])
        assert not target.intersection(ref['initial'])

    costs = [first.get(edge, protocol['cap']) for edge in sorted(target)]
    added = sorted(target.intersection(first))
    result = dict(panel=panel, term=term, seed=seed, arm=arm, status=run['status'],
                  initial=len(checked['initial']), final=len(checked['branches']),
                  expected=len(target), retained=len(added), extra=len(set(first)-target) if ref else None,
                  mean=stats.mean(costs) if costs else None, total=sum(costs),
                  first=min(costs, default=None), last=max(costs, default=None), witness=witness,
                  steps=run['steps'], solver=solver['checks'], candidates=len(run['events']),
                  replays=run['replay'], mismatch=run['replayStatus'].count('STATEMENT_MISMATCH'),
                  blocked=run['pruned'], closed=run['closed'], mapping=run['mapping'],
                  goals=run['initial'], pending=run['remaining'], unknown=solver['unknownChecks'],
                  unresolved=solver['unresolvedHardQueries'], failedChecks=solver['failedChecks'])
    events = [dict(term=term, seed=seed, arm=arm, branch=edge, step=first.get(edge))
              for edge in sorted(target)]
    return result, events


def run_batch(base, batch, protocol, arms):
    root = base if batch == 'run' else base / batch
    jobs = read_jsonl(root / (batch + '.jsonl'))
    audited = read_jsonl(root / 'checked.jsonl')
    jobspec = (root / (batch + '.plan')).read_text().splitlines()
    expected = {f'{term} {seed} {arm} {protocol["cap"]}' for term, seed in protocol['order'] for arm in arms}
    labels = [f"{r['term']} {r['seed']} {r['arm']} {r['stepLimit']}" for r in jobs]
    assert labels == jobspec and set(labels) == expected
    assert len(jobs) == len(audited) == len(expected)
    log = (root / (batch + '.log')).read_text().splitlines()
    totals = [int(line.split('|')[2]) for line in log if line.rstrip().endswith('| TOTAL')]
    assert totals == [r['steps'] for r in jobs]
    rows, edges = [], []
    for job, evidence in zip(jobs, audited):
        line, events = row(job, evidence, protocol)
        rows.append(line)
        edges.extend(events)
    counts = dict(runs=len(jobs), inputs=sum(r['candidates'] for r in rows),
                  outcomes=Counter(r['status'] for r in jobs), mapping=Counter(r['mapping'] for r in jobs),
                  feedback=Counter(s for r in jobs for s in r['replayStatus']),
                  diagnostics=Counter(m for r in jobs for m in r['diagnostics']),
                  solverUnknown=sum(r['unknown'] for r in rows), failedChecks=sum(r['failedChecks'] for r in rows),
                  unresolvedHard=sum(r['unresolved'] for r in rows), atCap=sum(r['steps'] == protocol['cap'] for r in rows))
    return rows, edges, counts


def aggregate(rows, arm):
    group = [r for r in rows if r['arm'] == arm]
    real = [r for r in group if r['panel'] == 'real']
    informative = [r for r in real if r['expected']]
    hard = [r for r in group if r['panel'] == 'hard']
    easy = [r for r in group if r['panel'] == 'easy']
    assert (len(real), len(informative), len(hard), len(easy)) == (24, 13, 9, 3)
    by_program = defaultdict(list)
    for r in informative:
        by_program[r['term']].append(r['mean'])
    assert len(by_program) == 5

    def witness_stats(panel):
        values = [r['witness'] for r in panel if r['witness'] is not None]
        return len(values), stats.mean(values) if values else None

    hard_count, hard_mean = witness_stats(hard)
    easy_count, easy_mean = witness_stats(easy)
    return dict(arm=arm, retained=sum(r['retained'] for r in real), other=sum(r['extra'] for r in real),
                pairs=stats.mean(r['mean'] for r in informative),
                macro=stats.mean(stats.mean(v) for v in by_program.values()),
                pooled=sum(r['total'] for r in informative) / sum(r['expected'] for r in informative),
                first=stats.mean(r['first'] for r in informative), last=stats.mean(r['last'] for r in informative),
                hard=hard_count, hardMean=hard_mean, easy=easy_count, easyMean=easy_mean,
                realSteps=sum(r['steps'] for r in real), checks=sum(r['solver'] for r in real),
                replays=sum(r['replays'] for r in real), fullSteps=sum(r['steps'] for r in group),
                errors=sum(r['status'] == 'ENGINE_FAILURE' for r in group),
                blocked=sum(r['blocked'] for r in group), remaining=sum(r['pending'] for r in real),
                early=sum(r['closed'] for r in real))


def compare(rows, arms):
    by_arm = {arm: {(r['term'], r['seed']): r['mean'] for r in rows if r['arm'] == arm and r['expected']}
              for arm in arms}
    selected = by_arm['NEAR']
    programs = sorted({term for term, seed in selected})
    for arm, baseline in by_arm.items():
        diff = {key: baseline[key] - value for key, value in selected.items()}
        leave_one_out = [stats.mean(delta for (term, _), delta in diff.items() if term != omit) for omit in programs]
        yield dict(reference=arm, nearWins=sum(d > 0 for d in diff.values()),
                   ties=sum(d == 0 for d in diff.values()), nearLosses=sum(d < 0 for d in diff.values()),
                   stepsSaved=stats.mean(diff.values()), medianSaved=stats.median(diff.values()),
                   percentSaved=100 * stats.mean(diff.values()) / stats.mean(baseline.values()),
                   leaveOneProgramOutMin=min(leave_one_out), leaveOneProgramOutMax=max(leave_one_out))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('data', type=Path)
    parser.add_argument('--out', type=Path)
    parser.add_argument('--primary-only', action='store_true')
    args = parser.parse_args()
    root = args.data
    dest = args.out or root
    dest.mkdir(parents=True, exist_ok=True)
    assert __debug__
    protocol = json.loads((root / 'protocol.json').read_text())
    assert set(protocol['arms']) == set(PRIMARY) and protocol['cap'] == 3500
    assert len(protocol['targets']) == 24 and sum(len(t['target']) for t in protocol['targets'].values()) == 34
    for name, digest in protocol['code'].items():
        path = (root / 'patched' / name) if name in ['UsvmEdgeGuidance.kt', 'TsInterpreter.kt'] else Path(__file__).with_name(name)
        assert hashlib.sha256(path.read_bytes()).hexdigest() == digest, name

    rows, edges, counts = run_batch(root, 'run', protocol, PRIMARY)
    info = {'run': counts}
    arms = PRIMARY
    if not args.primary_only:
        more, events, info['components'] = run_batch(root, 'components', protocol, EXTRA)
        rows.extend(more)
        edges.extend(events)
        hint_rows, hint_events, info['hint'] = run_batch(root, 'hint', protocol, ['HINT'])
        rows.extend(hint_rows)
        edges.extend(hint_events)
        arms = PRIMARY + EXTRA + ['HINT']

    summary = [aggregate(rows, arm) for arm in arms]
    curves = []
    for arm in arms:
        steps = [e['step'] for e in edges if e['arm'] == arm and e['step'] is not None]
        controls = [r['witness'] for r in rows if r['arm'] == arm and r['panel'] == 'hard' and r['witness']]
        for step in sorted({0, 40, 50, 100, 150, 200, 250, 300, 350, 3500, *steps, *controls}):
            curves.append(dict(arm=arm, step=step, retained=sum(s <= step for s in steps),
                               hard=sum(s <= step for s in controls)))

    write(dest, 'summary.csv', summary)
    write(dest, 'runs.csv', rows)
    write(dest, 'outcomes.csv', edges)
    write(dest, 'curves.csv', curves)
    write(dest, 'versus.csv', list(compare(rows, arms)))
    (dest / 'checks.json').write_text(json.dumps(info, indent=2, sort_keys=True) + '\n')
    print(json.dumps(info, indent=2))


if __name__ == '__main__':
    main()
