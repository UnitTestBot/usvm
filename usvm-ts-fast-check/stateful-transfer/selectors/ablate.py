"""Post-hoc component checks in a separate build. Keep the primary study frozen."""
from pathlib import Path
import json
import shutil
import sys

root = Path(sys.argv[1])
out = root / 'components'
out.mkdir(exist_ok=False)
for folder in ['base', 'cases']:
    shutil.copytree(root / folder, out / folder)

# Keep the exact source tree, compiled harness and models matched to the original experiment.
for name in ['Study.kt', 'build.sh', 'env.sh', 'launch.sh', 'overlay.py', 'Selector.kt.inc']:
    shutil.copyfile(name, out / name)

def replace(file, before, after):
    path = out / file
    content = path.read_text()
    assert content.count(before) == 1
    path.write_text(content.replace(before, after))

replace('base/UsvmEdgeGuidance.kt', 'if (hits > 0) covered += goal',
        'if (hits > 0 && Trial.arm != "BLIND") covered += goal')
replace('Selector.kt.inc', 'val pending = available',
        'val pending = if (policy == "STATIC") initialGoals else available')
replace('Selector.kt.inc', 'if (crossed.getValue(bestCrossing).isNotEmpty()) return bestCrossing',
        '''val preferCrossing = policy != "DIST" && crossed.getValue(bestCrossing).isNotEmpty()
            if (preferCrossing) return bestCrossing
            if (policy == "CROSS") return queue.last()''')
replace('Selector.kt.inc', 'val nearest = policy == "NEAR"', 'val nearest = true')

order = json.loads((root / 'protocol.json').read_text())['order']
jobs = []
for i, (term, seed) in enumerate(order):
    arms = ['STATIC', 'CROSS', 'DIST', 'BLIND']
    pos = i % len(arms)
    for arm in arms[pos:] + arms[:pos]:
        jobs.append(f'{term} {seed} {arm} 3500')

(out / 'components.plan').write_text('\n'.join(jobs) + '\n')
