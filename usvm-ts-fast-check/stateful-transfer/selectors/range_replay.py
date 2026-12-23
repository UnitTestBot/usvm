"""Replay on the interior domains using the archived sources, draw digests and controls."""
import argparse
from collections import defaultdict
import gzip
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import zipfile


def fixture(data):
    root = data / 'ranges'
    source = data.parent / 'directions/real/usvm-real-classes-v2.zip'
    plan = json.loads((root / 'protocol.json').read_text())
    assert hashlib.sha256(source.read_bytes()).hexdigest() == plan['source']
    pinned = data.parent / 'selector-audit/clients.zip'
    terms = sorted({term for term, _ in plan['order']})
    with zipfile.ZipFile(source) as archive, zipfile.ZipFile(pinned) as original:
        seal = json.loads(original.read('seal.json'))
        content = {k: original.read(k) for k in original.namelist()}
        for term in terms:
            control = archive.read(f'control/interior/{term}.json')
            seeds = [d['seed'] for d in json.loads(control)['digests']]
            draws = json.loads(gzip.decompress(archive.read(f'draws/interior/{term}.json.gz')))
            content[f'prefix/{term}.json'] = json.dumps([row[:160] for row in draws]).encode()
            content[f'control/main/{term}.json'] = control
            assert sorted(seeds) == sorted(s for t, s in plan['order'] if t == term)
            if term == terms[0]:
                seal['seeds'] = seeds
            assert seeds == seal['seeds']
            props = [json.loads((root / 'cases' / term / f'{seed}.json').read_text())['property'] for seed in seeds]
            assert props[0] == props[1] == props[2]
            key, = [name for name in content if name.endswith(f'/subjects/{term}/property.json')]
            content[key] = json.dumps(props[0]).encode()
        content['seal.json'] = json.dumps(seal).encode()

    with zipfile.ZipFile(root / 'interior.zip', 'x') as out:
        for path, blob in sorted(content.items()):
            out.writestr(zipfile.ZipInfo(path), blob)


def replay(data, node):
    root = data / 'ranges'
    sys.path.insert(0, str(data.parent / 'selector-audit'))
    import audit

    assert hashlib.sha256((data.parent / 'selector-audit/clients.zip').read_bytes()).hexdigest() == audit.FIXTURE
    rows = [json.loads(line) for line in (root / 'ranges.jsonl').read_text().splitlines()]
    grouped = defaultdict(list)
    for i, row in enumerate(rows):
        assert all(event['outcome'] == 'HOLDS' for event in row['events'])
        entry = dict(term=row['term'], seed=row['seed'], arm=row['arm'], _id=i,
                     inputs=[e['args'] for e in row['events']])
        grouped[row['term']].append(entry)

    with zipfile.ZipFile(root / 'interior.zip') as z, tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        audit.install(z, work)
        seal = audit.read(z, 'seal.json')
        origins = {c['term']: name for name in ['panel', 'coords'] for c in audit.read(z, name + '/selection.json')}
        results = [None] * len(rows)
        for term, group in grouped.items():
            receipts = audit.replay(z, work, node, term, group, origins[term], seal)
            for request, checked in zip(group, receipts):
                results[request['_id']] = checked

    for result in results:
        assert result is not None
        print(json.dumps(result, separators=(',', ':'), allow_nan=False))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('data', type=Path)
    parser.add_argument('--node', default='node')
    parser.add_argument('--fixture', action='store_true')
    args = parser.parse_args()
    if args.fixture:
        fixture(args.data)
    else:
        replay(args.data, args.node)
