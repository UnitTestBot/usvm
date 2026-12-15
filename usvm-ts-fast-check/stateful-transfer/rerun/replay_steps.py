"""Verify independently emitted inputs. Only original programs, prefixes and schedules may be reused."""
import json
import argparse
import subprocess
import sys
from pathlib import Path
import shutil
import csv
from collections import Counter

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('reference', type=Path)
parser.add_argument('work', type=Path)
args = parser.parse_args()
base = args.reference.resolve()
root = args.work.resolve()
study = root / 'step-results'
code = Path(__file__).resolve().parents[1] / 'selectors'
audit = root / 'selector-audit'
audit.mkdir(exist_ok=True)
for file in ['audit.py', 'clients.zip', 'typescript-5.9.2.tgz', 'shallowequal-1.1.0.tgz']:
    shutil.copyfile(base.parent / 'selector-audit' / file, audit / file)
study.mkdir(exist_ok=True)
for folder in ['patched', 'cases', 'prefix']:
    shutil.copytree(base / folder, study / folder, dirs_exist_ok=True)
shutil.copyfile(base / 'protocol.json', study / 'protocol.json')
changes = {}


def run(name, *opts, output=None):
    cmd = [sys.executable, '-B', str(code / name), str(study), *opts]
    if output:
        with output.open('wb') as stream:
            subprocess.run(cmd, stdout=stream, check=True)
    else:
        subprocess.run(cmd, check=True)


for batch in ['run', 'components', 'hint', 'ranges']:
    saved = root / 'selectors' / ('primary' if batch == 'run' else batch)
    source = base if batch == 'run' else base / batch
    dest = study if batch == 'run' else study / batch
    dest.mkdir(exist_ok=True)
    for ext, name in [('plan', 'jobs.plan'), ('jsonl', 'output.jsonl'), ('log', 'output.log')]:
        shutil.copyfile(saved / name, dest / (batch + '.' + ext))
    assert (dest / (batch + '.plan')).read_bytes() == (source / (batch + '.plan')).read_bytes()
    if batch == 'ranges':
        for name in ['protocol.json', 'interior.zip']:
            shutil.copyfile(source / name, dest / name)
        run('range_replay.py', output=dest / 'checked.jsonl')
    else:
        label = batch if batch == 'run' else batch + '/' + batch
        run('replay.py', '--run', label, output=dest / 'checked.jsonl')
    old = list(map(json.loads, (source / (batch + '.jsonl')).read_text().splitlines()))
    new = list(map(json.loads, (dest / (batch + '.jsonl')).read_text().splitlines()))
    assert len(old) == len(new)
    changes[batch] = dict(runs=len(new), different={key: sum(a[key] != b[key] for a,b in zip(old,new))
                          for key in ['status', 'steps', 'initial', 'remaining', 'replayStatus']})
    print(batch, changes[batch], flush=True)
run('score.py')
run('score_ranges.py')
run('figure.py')
run('explore.py')

for name in ['ranking.csv', 'programs.csv', 'outcomes.csv', 'interior-outcomes.csv', 'curves.csv']:
    changes[name] = (base / name).read_bytes() == (study / name).read_bytes()
(study / 'replication.json').write_text(json.dumps(changes, indent=2) + '\n')
