"""Local, self-contained step-budget explorer for both real-client panels."""
import csv
import json
from pathlib import Path
import sys


def rows(root, path):
    return list(csv.DictReader((root / path).read_text().splitlines()))


def panel(root, file, arms):
    times = {arm: [] for arm in arms}
    for row in rows(root, file):
        if row['arm'] in times and row['step']:
            times[row['arm']].append(int(row['step']))
    return {name: sorted(values) for name, values in times.items()}


def main(root):
    ranking = rows(root, 'ranking.csv')
    arms = [r['arm'] for r in ranking]
    model = dict(ranking=ranking, programs=rows(root, 'programs.csv'),
                 primary=panel(root, 'outcomes.csv', arms), interior=panel(root, 'interior-outcomes.csv', arms))
    template = Path(__file__).with_name('explore.html').read_text()
    (root / 'explore.html').write_text(template.replace('__DATA__', json.dumps(model, ensure_ascii=False)))


if __name__ == '__main__':
    main(Path(sys.argv[1]))
