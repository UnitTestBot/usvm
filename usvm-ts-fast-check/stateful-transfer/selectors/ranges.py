"""Sensitivity analysis on the previously archived interior domains of seven clients."""
from pathlib import Path
import hashlib
import json
import random
import shutil
import sys
import zipfile

root = Path(sys.argv[1])
out = root / 'ranges'
out.mkdir(exist_ok=False)
shutil.copytree(root / 'base', out / 'base')
shutil.copytree(root / 'cases/node_modules', out / 'cases/node_modules')
for name in ['Study.kt', 'build.sh', 'env.sh', 'launch.sh', 'overlay.py', 'Selector.kt.inc']:
    shutil.copyfile(name, out / name)


def replace(file, before, after):
    path = out / file
    content = path.read_text()
    assert content.count(before) == 1
    path.write_text(content.replace(before, after))


replace('base/UsvmEdgeGuidance.kt', 'private val initialCovered: Set<Goal>',
        '''private val initialCovered: Set<Goal>
    private val landmarks = linkedSetOf<Goal>()''')
replace('base/UsvmEdgeGuidance.kt', 'initialCovered = covered.toSet()',
        '''initialCovered = covered.toSet()
        if (Trial.arm == "HINT") landmarks.addAll(initialCovered)''')
replace('base/UsvmEdgeGuidance.kt', 'val previousSize = completedTransitions.size',
        '''if (landmarks.isNotEmpty()) {
            val visited = traversedGoals(state, landmarks)
            landmarks.removeAll(visited)
        }
        val previousSize = completedTransitions.size''')
replace('Selector.kt.inc', 'val pending = available',
        'val pending = if (policy == "HINT") available + landmarks else available')
replace('Selector.kt.inc', 'val nearest = policy == "NEAR"',
        'val nearest = policy == "NEAR" || policy == "HINT"')

archive = root.parent / 'directions/real/usvm-real-classes-v2.zip'
sha = hashlib.sha256(archive.read_bytes()).hexdigest()
assert sha == '480c50475a25d613bdf40c0a270ddf56e2dc49f1a2109c852aa61b371406e685'
targets, order = {}, []
with zipfile.ZipFile(archive) as z:
    for path in sorted(z.namelist()):
        if not path.startswith('compare/combined/interior/') or not path.endswith('-G/campaign.json'):
            continue
        data = json.loads(z.read(path))
        ref = json.loads(z.read(path.replace('-G/campaign.json', '-S/score.json')))
        term = path.split('/')[3]
        source = Path(data['metadata']['sourceRoot'])
        prefix = data['result']['concrete']
        seed = prefix['seed']
        assert prefix['numRuns'] == 160 and prefix['numSkips'] == 0
        assert ref['term'] == term and ref['seed'] == seed
        dest = out / 'cases' / term
        for name, digest in prefix['coverage']['identity']['sourceSha256'].items():
            rel = Path(name).relative_to(source)
            assert '..' not in rel.parts
            content = z.read(name)
            assert hashlib.sha256(content).hexdigest() == digest
            assert content == (root / 'cases' / term / 'src' / rel).read_bytes()
            destfile = dest / 'src' / rel
            destfile.parent.mkdir(parents=True, exist_ok=True)
            destfile.write_bytes(content)
        body = dict(term=term, seed=seed, kind='real', root=str(source), property=data['property'], coverage=prefix['coverage'])
        (dest / f'{seed}.json').write_text(json.dumps(body))
        order.append([term, seed])
        targets[f'{term}:{seed}'] = dict(initial=ref['initial'], target=sorted(set(ref['branches']) - set(ref['initial'])))

assert len(targets) == len(order) == 21 and sum(len(ref['target']) for ref in targets.values()) == 78
arms = ['BFS', 'DFS', 'RANDOM', 'MIX', 'NURS', 'NEAR', 'FOCUS', 'HINT']
rng = random.Random(806401)
rng.shuffle(order)
rng.shuffle(arms)
jobs = []
for i, (term, seed) in enumerate(order):
    index = i % len(arms)
    for arm in arms[index:] + arms[:index]:
        jobs.append(f'{term} {seed} {arm} 3500')
(out / 'ranges.plan').write_text('\n'.join(jobs) + '\n')
study = dict(arms=arms, order=order, targets=targets, cap=3500, source=sha,
             decision='Exploratory sensitivity on reused clients. Require retention of all gains in both panels and all control witnesses. Choose the smallest worst ratio of pair means to BFS across the two panels. Break ties by simpler policy. Report panels separately.')
(out / 'protocol.json').write_text(json.dumps(study, indent=2) + '\n')
