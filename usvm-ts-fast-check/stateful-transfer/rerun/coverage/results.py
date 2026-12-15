"""Recompute counts and paired times from measured processes and independent replay receipts."""
import argparse
from collections import Counter, defaultdict
import csv
import gzip
import json
from pathlib import Path
from statistics import median

from campaign import ARMS, compare, digest, inspect, read, sha
from node_panel import aggregate, check, inspect as inspect_node


def read_nodes(base):
    folder = base / 'node'
    plan = read(folder / 'plan.json')
    rows = []
    for i, job in enumerate(plan['jobs']):
        data = (folder / f'{i:02}.json.gz').read_bytes()
        attempts = json.loads(gzip.decompress(data))
        row = inspect_node(job, attempts)
        row['sha256'] = sha(data)
        rows.append(row)
    report = dict(plan=digest(plan), rows=rows, summary=aggregate(rows))
    check(report == read(folder / 'summary.json'), 'changed Node evidence')
    return {(r['panel'], r['term'], r['seed']): r for r in rows}


def mapping_limits(base):
    counts = Counter()
    for path in (base / 'node').glob('*.json.gz'):
        records = json.loads(gzip.decompress(path.read_bytes()))
        batch, = [r['coverage'] for r in records if r['mode'] == 'batch']
        counts['noExactIf'] += not any(file['branches'] for file in batch['branches'])
        counts['partialStatements'] += any(file['partial'] for file in batch['statements'])
        counts['emptyFileHits'] += any(not file['hits'] for file in batch['statements'])
    return dict(counts)


def read_campaigns(base, nodes):
    root = base / 'campaigns'
    seen = set()
    for block in read(root / 'blocks.json'):
        folder = root / block['name']
        plan = read(folder / 'plan.json')
        report = read(folder / 'summary.json')
        outcomes = read(folder / 'outcomes.json')
        check(plan == report['plan'] and plan['terms'] == block['terms'], 'block plan')
        check(block['seed'] == plan['seed'] == outcomes['seed'] and plan['panel'] == block['panel'], 'block id')
        check(len(report['pairs']) == len(block['terms']) == len(outcomes['rows']), 'block size')
        for index, term in enumerate(block['terms']):
            key = block['panel'], term, block['seed']
            check(key not in seen, 'duplicate pair')
            seen.add(key)
            order = list(ARMS if index % 2 == 0 else ARMS[::-1])
            data = (folder / term / 'original/request.json').read_bytes()
            check(sha(data) == plan['requestSha256'][term], 'request')
            runs = {arm: inspect(folder / term / arm, arm, data) for arm in order}
            pair = compare(term, order, runs)
            check(pair == report['pairs'][index], 'changed campaign')
            node = nodes[key]
            scores = outcomes['rows'][term]
            check(scores['P']['prefix'] == node['modes']['direct']['prefix'], 'direct reference')
            confirmations = {}
            for arm in ARMS:
                row = scores[arm]
                path = folder / term / arm / 'campaign.json'
                result = read(path)['result'] if path.is_file() else {}
                confirmations[arm] = (result.get('confirmation') or {}).get('status')
                if row['checked'] or row.get('confirmedViolation'):
                    check(row['prefix'] == scores['P']['prefix'], 'different replay prefix')
                    check(row['campaignSha256'] == runs[arm]['campaignSha256'], 'wrong replay source')
            yield dict(panel=key[0], term=term, seed=key[2], denominator=outcomes['denominators'][term],
                       pair=pair, scores=scores, confirmations=confirmations)
    check(seen == nodes.keys() and len(seen) == 54, 'paired schedule')


def paired_time(triples):
    if not triples:
        return dict(n=0)
    saved = [x-y for _, x, y in triples]
    by_program = defaultdict(list)
    for term, x, y in triples:
        by_program[term].append(x-y)
    wins = sum(x > 0 for x in saved)
    ties = saved.count(0)
    return dict(n=len(triples), original=median(x for _, x, _ in triples), candidate=median(y for _, _, y in triples),
                medianSaving=median(saved), medianPercentSaved=median(100 * (x-y)/x for _, x, y in triples if x),
                wins=wins, ties=ties, losses=len(triples)-ties-wins, programs=len(by_program),
                programsFaster=sum(median(values) > 0 for values in by_program.values()))


def clean_clock(row):
    return all(abs(gap) < 1000 for gap in row['pair']['clockGapMs'].values())


def times(rows):
    output = {}
    for metric in ('executionTimeMillis', 'pbtReceivedAtMillis', 'elapsedMillis', 'wallMs', 'firstTargetMs'):
        triples = []
        for row in rows:
            if not clean_clock(row):
                continue
            if metric == 'firstTargetMs':
                values = [(row['scores'][arm].get('first') or {}).get('at') for arm in ARMS]
            else:
                values = [row['pair']['runs'][arm].get(metric) for arm in ARMS]
            if None not in values:
                triples.append((row['term'], *values))
        output[metric] = paired_time(triples)
    return output


def coverage(rows):
    result = {}
    den = {r['term']: r['denominator'] for r in rows}
    for key in ('standard100', 'prefix'):
        edges = {(r['term'], edge) for r in rows for edge in r['scores']['P'][key+'Branches']}
        hits = [r['term'] for r in rows if r['scores']['P'][key+'Target']]
        result[key] = dict(unique=len(edges), denominator=sum(den.values()), hits=len(hits), targets=len(set(hits)),
                           checked=len(rows))
    for arm in ('P', *ARMS):
        unique, targets, total, hits, checked, violations = set(), set(), 0, 0, 0, 0
        changes = Counter()
        direct_only, hybrid_only, earlier = set(), set(), Counter()
        direct_outcomes = set()
        for r in rows:
            score = r['scores'][arm]
            violations += bool(score.get('confirmedViolation'))
            if not score['checked']:
                continue
            checked += 1
            sites = set(score['branches'])
            direct = r['scores']['P']
            direct_outcomes.update((r['term'], site) for site in direct['branches'])
            unique.update((r['term'], site) for site in sites)
            if score['hit'] and direct['hit'] and clean_clock(r):
                delta = score['first']['at'] - direct['first']['at']
                earlier['direct' if delta > 0 else 'tie' if delta == 0 else 'hybrid'] += 1
            if score['hit'] and not direct['hit']:
                hybrid_only.add((r['term'], r['seed']))
            if direct['hit'] and not score['hit']:
                direct_only.add((r['term'], r['seed']))
            total += len(sites)
            if score['hit']:
                targets.add(r['term'])
                hits += 1
            diff = len(sites) - len(r['scores']['P']['branches'])
            changes['win' if diff > 0 else 'loss' if diff < 0 else 'tie'] += 1
        result[arm] = dict(checked=checked, unique=len(unique), denominator=sum(den.values()), observations=total,
                           uniqueAdded=sorted(map(list, unique-direct_outcomes)), uniqueLost=sorted(map(list, direct_outcomes-unique)),
                           directOnlyHits=len(direct_only), hybridOnlyHits=len(hybrid_only), earlier=dict(earlier),
                           targets=len(targets), hits=hits, confirmedViolations=violations, vsDirect=dict(changes))
    return result


def summary(rows):
    valid = [r for r in rows if r['pair']['sameFeedback']]
    matched = [r for r in rows if all(r['scores'][arm]['checked'] for arm in ARMS)]
    strict = [r for r in matched if all(r['scores'][arm]['strict'] for arm in ARMS)]
    stable = [r for r in matched if r['pair']['sameFeedback']
              and all(r['pair']['runs'][a]['stop'] == 'COMPLETED' for a in ARMS)
              and r['pair']['runs']['original']['symbolic'] == r['pair']['runs']['candidate']['symbolic']]
    reversals = [dict(term=r['term'], seed=r['seed'], delta=r['pair']['candidateMinusOriginalMs'])
                 for r in valid if clean_clock(r) and r['pair']['candidateMinusOriginalMs']['pbtReceivedAtMillis'] < 0
                 and r['pair']['candidateMinusOriginalMs']['wallMs'] > 0]
    return dict(n=len(rows), clockOK=sum(map(clean_clock, rows)), verified=sum(r['pair']['verified'] for r in rows),
                sameFeedback=len(valid), strictPairs=len(strict), matched=len(matched), earlierPrefixLaterEnd=reversals,
                statuses={a: dict(Counter(r['pair']['runs'][a].get('symbolic') or 'missing' for r in rows)) for a in ARMS},
                confirmations={a: dict(Counter(r['confirmations'][a] or 'none' for r in rows)) for a in ARMS},
                checks={k: sum(bool(r['pair']['same'].get(k)) for r in rows)
                        for k in sorted({k for r in rows for k in r['pair']['same']})},
                allTimed=times(rows), equalFeedbackTimed=times(valid), sameCompletedStatusTimed=times(stable),
                byFirstArm={arm: times([r for r in valid if r['pair']['order'][0] == arm]) for arm in ARMS},
                all=coverage(rows), matchedCoverage=coverage(matched), strictCoverage=coverage(strict))


def csv_row(row, node):
    pair = row['pair']
    line = {key: row[key] for key in ('panel', 'term', 'seed', 'denominator')}
    line.update(first=pair['order'][0], clockOK=clean_clock(row), feedback=pair['sameFeedback'],
                full=pair['verified'], nodeClockOK=node['clockOK'])
    line.update({'node_'+mode: rec['wallMs'] for mode, rec in node['modes'].items()})
    for arm, score in row['scores'].items():
        line[arm+'_outcomes'] = len(score['branches']) if score['checked'] else None
        line[arm+'_hit'] = score.get('hit')
        line[arm+'_strict'] = score.get('strict')
        line[arm+'_confirmedViolation'] = score.get('confirmedViolation')
        line[arm+'_error'] = score.get('error')
    for arm, run in pair['runs'].items():
        line[arm+'_confirmation'] = row['confirmations'][arm]
        for key in ('executionTimeMillis', 'pbtReceivedAtMillis', 'elapsedMillis', 'wallMs', 'stop', 'symbolic',
                    'admitted', 'activeHint', 'watchdog'):
            line[arm+'_'+key] = run.get(key)
        line[arm+'_targetMs'] = (row['scores'][arm].get('first') or {}).get('at')
    return line


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base', type=Path)
    parser.add_argument('--write', action='store_true')
    args = parser.parse_args()
    nodes = read_nodes(args.base)
    rows = list(read_campaigns(args.base, nodes))
    data = dict(node=aggregate(list(nodes.values())), mapping=mapping_limits(args.base), combined=summary(rows))
    for panel in ('eight', 'ten'):
        data[panel] = summary([r for r in rows if r['panel'] == panel])
    table = [csv_row(r, nodes[r['panel'], r['term'], r['seed']]) for r in rows]
    path = args.base / 'results.json'
    csv_path = args.base / 'pairs.csv'
    if args.write:
        with path.open('x') as out:
            json.dump(data, out, indent=2, allow_nan=False)
            out.write('\n')
        with csv_path.open('x', newline='') as out:
            writer = csv.DictWriter(out, fieldnames=table[0])
            writer.writeheader()
            writer.writerows(table)
    else:
        check(read(path) == data, 'summary mismatch')
        with csv_path.open(newline='') as src:
            expected = [{k: '' if v is None else str(v) for k, v in r.items()} for r in table]
            check(list(csv.DictReader(src)) == expected, 'table mismatch')
    print(json.dumps(dict(node=data['node'], timed=data['combined']['equalFeedbackTimed'],
                          eight=data['eight']['all'], ten=data['ten']['all']), indent=2))


if __name__ == '__main__':
    main()
