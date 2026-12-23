"""Read the 160 exact fast-check tuples used for the four control programs."""
import json
import struct
import sys
from pathlib import Path

base = Path(sys.argv[1])
out = base / 'prefix'
out.mkdir(exist_ok=True)
for file in (base.parent / 'directions/native').glob('*/*/PS/campaign.json'):
    data = json.loads(file.read_text())['result']['concrete']
    name = file.parts[-4]
    seed = data['seed']
    case = json.loads((base / 'cases' / name / f'{seed}.json').read_text())
    assert data['coverage'] == case['coverage']
    inputs = []
    for record in data['inputExport']['records']:
        assert record['admission'] == 'admitted' and record['outcome'] == 'holds'
        items = record['input']['value']['elements']
        values = [struct.unpack('>d', bytes.fromhex(c['bits']))[0] for c in items]
        assert all(v.is_integer() for v in values)
        inputs.append(list(map(int, values)))

    assert len(inputs) == 160
    (out / f'{name}-{seed}.json').write_text(json.dumps(inputs) + '\n')
