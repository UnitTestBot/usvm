import hashlib, json, sys, zipfile
from pathlib import Path

base = Path(sys.argv[1])
dest = base / 'cases'
dest.mkdir(exist_ok=True)
def save(data, kind, term):
    root = Path(data['metadata']['sourceRoot'])
    result = data['result']['concrete']
    assert result['numRuns'] == 160 and result['numSkips'] == 0
    seed = result['seed']
    directory = dest / term
    source = directory / 'src'
    source.mkdir(parents=True, exist_ok=True)
    coverage = result['coverage']
    for path, expected in coverage['identity']['sourceSha256'].items():
        module = Path(path).relative_to(root)
        assert '..' not in module.parts
        content = archive.read(path) if kind == 'real' else Path(path).read_bytes()
        assert hashlib.sha256(content).hexdigest() == expected
        target = source / module
        if target.exists():
            assert target.read_bytes() == content
        else:
            target.parent.mkdir(exist_ok=True, parents=True)
            target.write_bytes(content)
    body = dict(term=term, seed=seed, kind=kind, root=str(root), property=data['property'], coverage=coverage)
    (directory / f'{seed}.json').write_text(json.dumps(body))
with zipfile.ZipFile(base.parent / 'directions/real/usvm-real-classes-v2.zip') as archive:
    for f in archive.namelist():
        if f.startswith('compare/combined/main/') and f.endswith('-G/campaign.json'):
            save(json.loads(archive.read(f)), 'real', f.split('/')[3])
for f in (base.parent / 'directions/native').glob('*/*/PS/campaign.json'):
    save(json.loads(f.read_text()), 'control', f.parts[-4])
files = sorted(dest.glob('*/*.json'))
assert len(files)==36
print(len(files), list(sorted({f.parent.name for f in files})))
