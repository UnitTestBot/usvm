"""Separate robustness analysis. Clients are reused, so never pool the panels."""
import argparse
import csv
import json
from pathlib import Path
import statistics as stats
from score import run_batch, write


def pair_stats(group, reference):
    delta = [reference[k] - group[k] for k in group]
    return dict(wins=sum(d > 0 for d in delta), ties=sum(d == 0 for d in delta),
                losses=sum(d < 0 for d in delta), medianSaved=stats.median(delta),
                pctSaved=100 * stats.mean(delta) / stats.mean(reference.values()))


def pair_scores(rows, arm):
    return {(r['term'], r['seed']): float(r['mean']) for r in rows if r['arm'] == arm and r['mean']}


def evaluate(primary, other, arms):
    base = {r['arm']: r for r in primary}
    second = {arm: pair_scores(other, arm) for arm in arms}
    summary = []
    for arm in arms:
        first = base[arm]
        cases = [r for r in other if r['arm'] == arm]
        assert len(cases) == 21 and len(second[arm]) == 21
        mean = stats.mean(second[arm].values())
        retained = sum(r['retained'] for r in cases)
        errors = sum(r['status'] == 'ENGINE_FAILURE' for r in cases)
        all_covered = int(first['retained']) == 34 and retained == 78
        complete = int(first['hard']) == 9 and int(first['easy']) == 3
        eligible = all_covered and complete and errors == int(first['errors']) == 0
        main_ratio = float(first['pairs']) / float(base['BFS']['pairs'])
        second_ratio = mean / stats.mean(second['BFS'].values())
        summary.append(dict(arm=arm, eligible=eligible, primary=float(first['pairs']), interior=mean,
                            worstRatio=max(main_ratio, second_ratio), retained=retained,
                            extra=sum(r['extra'] for r in cases), errors=errors,
                            pooled=sum(r['total'] for r in cases) / 78,
                            steps=sum(r['steps'] for r in cases), checks=sum(r['solver'] for r in cases),
                            replays=sum(r['replays'] for r in cases),
                            **pair_stats(second[arm], second['BFS'])))
    return sorted(summary, key=lambda r: (not r['eligible'], r['worstRatio'], r['arm']))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('data', type=Path)
    parser.add_argument('--out', type=Path)
    args = parser.parse_args()
    dest = args.out or args.data
    root = args.data
    plan = json.loads((root / 'ranges/protocol.json').read_text())
    assert len(plan['order']) == 21 and len(plan['arms']) == 8
    assert sum(len(t['target']) for t in plan['targets'].values()) == 78
    rows, edges, counts = run_batch(root, 'ranges', plan, plan['arms'])
    primary = list(csv.DictReader((dest / 'summary.csv').read_text().splitlines()))
    main_rows = list(csv.DictReader((dest / 'runs.csv').read_text().splitlines()))
    ranking = evaluate(primary, rows, plan['arms'])
    write(dest, 'ranking.csv', ranking)
    write(dest, 'interior.csv', rows)
    write(dest, 'interior-outcomes.csv', edges)
    (dest / 'range-checks.json').write_text(json.dumps(counts, indent=2, sort_keys=True) + '\n')

    pairs = []
    programs = []
    for label, panel in [('primary', main_rows), ('interior', rows)]:
        arm_scores = {arm: pair_scores(panel, arm) for arm in plan['arms']}
        names = sorted({term for term, _ in arm_scores['BFS']})
        for name in names:
            values = {arm: stats.mean(v for (term, seed), v in scores.items() if term == name)
                      for arm, scores in arm_scores.items()}
            instances = sum(term == name for term, _ in arm_scores['BFS'])
            programs.append(dict(panel=label, term=name, pairs=instances, **values))

        for arm, scores in arm_scores.items():
            for ref in plan['arms']:
                reference = arm_scores[ref]
                omitted = [stats.mean(reference[k]-scores[k] for k in scores if k[0] != name) for name in names]
                pairs.append(dict(panel=label, arm=arm, reference=ref, **pair_stats(scores, reference),
                                  looMin=min(omitted), looMax=max(omitted)))

    write(dest, 'pairs.csv', pairs)
    write(dest, 'programs.csv', programs)
    print(json.dumps(counts))
    print('Best worst-case ratio', ranking[0]['worstRatio'],
          [r['arm'] for r in ranking if r['eligible'] and r['worstRatio'] == ranking[0]['worstRatio']])


if __name__ == '__main__':
    main()
