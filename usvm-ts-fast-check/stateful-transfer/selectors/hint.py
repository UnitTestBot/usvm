"""Post-hoc experiment. Allow an already covered site to rank states until its first completion."""
from pathlib import Path
import json
import shutil
import sys

root = Path(sys.argv[1])
out = root / 'hint'
out.mkdir(exist_ok=False)
for folder in ['base', 'cases']:
    shutil.copytree(root / folder, out / folder)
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
        landmarks.addAll(initialCovered)''')
replace('base/UsvmEdgeGuidance.kt', 'val previousSize = completedTransitions.size',
        '''val visited = traversedGoals(state, landmarks)
        landmarks.removeAll(visited)
        val previousSize = completedTransitions.size''')
replace('Selector.kt.inc', 'val pending = available', 'val pending = available + landmarks')
replace('Selector.kt.inc', 'val nearest = policy == "NEAR"', 'val nearest = true')

order = json.loads((root / 'protocol.json').read_text())['order']
(out / 'hint.plan').write_text(''.join(f'{term} {seed} HINT 3500\n' for term, seed in order))
