"""Run from the evidence archive with Python 3.9+ and Node.js 22."""
from pathlib import Path
import hashlib
import os
import shutil
import subprocess
import sys
import tempfile


def verify():
    assert __debug__
    root = Path(__file__).resolve().parents[2]
    data = root / 'selectors'
    code = Path(__file__).resolve().parent
    node = os.environ.get('NODE', 'node')
    for line in (root / 'SHA256SUMS').read_text().splitlines():
        expected, label = line.split('  ', 1)
        assert hashlib.sha256((root / label).read_bytes()).hexdigest() == expected, label

    def python(*args, **kwargs):
        subprocess.run([sys.executable, '-B', *args], cwd=code, check=True, **kwargs)

    python('-m', 'unittest', '-v', 'test_score')
    with tempfile.TemporaryDirectory() as work:
        out = Path(work)
        for run, receipt in [('run', 'checked.jsonl'), ('components/components', 'components/checked.jsonl'),
                             ('hint/hint', 'hint/checked.jsonl')]:
            if '--tables-only' not in sys.argv:
                with (out / 'test.jsonl').open('wb') as stream:
                    python('replay.py', data, '--node', node, '--run', run, stdout=stream)
                assert (data / receipt).read_bytes() == (out / 'test.jsonl').read_bytes(), receipt

        if '--tables-only' not in sys.argv:
            with (out / 'range-test.jsonl').open('wb') as stream:
                python('range_replay.py', data, '--node', node, stdout=stream)
            assert (data / 'ranges/checked.jsonl').read_bytes() == (out / 'range-test.jsonl').read_bytes()
        python('score.py', data, '--out', out)
        python('score_ranges.py', data, '--out', out)
        for name in ['run.jsonl', 'checked.jsonl', 'protocol.json']:
            shutil.copyfile(data / name, out / name)
        python('figure.py', out)
        python('explore.py', out)
        for name in ['runs.csv', 'outcomes.csv', 'summary.csv', 'versus.csv', 'curves.csv', 'checks.json', 'figure.en.svg',
                     'ranking.csv', 'interior.csv', 'interior-outcomes.csv', 'range-checks.json', 'pairs.csv', 'programs.csv', 'explore.html']:
            assert (out / name).read_bytes() == (data / name).read_bytes(), name

    print('Archive, step totals, schedule, matched scores and figure verified.')
    if '--tables-only' not in sys.argv:
        print('All four native replay receipts reproduced.')


if __name__ == '__main__':
    verify()
