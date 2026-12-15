"""Independently execute every emitted tuple. Keep repeats in emission order."""
import argparse
import json
import subprocess
import sys
from pathlib import Path


def key(r):
    return r['term'], r['seed'], r['arm']


def lines(rows):
    return ''.join(json.dumps(row, separators=(',', ':')) + '\n' for row in rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('data', type=Path)
    parser.add_argument('--node', default='node')
    parser.add_argument('--run', default='run')
    args = parser.parse_args()
    data = args.data.resolve()
    protocol = json.loads((data / 'protocol.json').read_text())
    jobs = [json.loads(line) for line in (data / (args.run + '.jsonl')).read_text().splitlines()]
    assert len(set(map(key, jobs))) == len(jobs)

    native, examples = [], []
    for r in jobs:
        k = f"{r['term']}:{r['seed']}"
        if k in protocol['targets']:
            assert all(e['outcome'] == 'HOLDS' for e in r['events'])
            native.append(dict(term=r['term'], seed=r['seed'], arm=r['arm'], inputs=[e['args'] for e in r['events']]))
        else:
            examples.append(r)

    verified = []
    if native:
        script = data.parent / 'selector-audit/audit.py'
        result = subprocess.run([sys.executable, '-B', str(script), '--node', args.node],
                                input=lines(native), text=True, capture_output=True)
        if result.returncode:
            sys.stderr.write(result.stderr)
            result.check_returncode()
        verified.extend(map(json.loads, result.stdout.splitlines()))
    if examples:
        script = Path(__file__).with_name('controls.cjs')
        result = subprocess.run([args.node, str(script), str(data)], input=lines(examples),
                                text=True, stdout=subprocess.PIPE, check=True)
        verified.extend(map(json.loads, result.stdout.splitlines()))

    index = {key(v): v for v in verified}
    assert len(verified) == len(jobs) == len(index)
    ordered = [index[key(r)] for r in jobs]
    for r, v in zip(jobs, ordered):
        assert [e['args'] for e in r['events']] == [e['inputs'] for e in v['events']]
    sys.stdout.write(lines(ordered))


if __name__ == '__main__':
    main()
