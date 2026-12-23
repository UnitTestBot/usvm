"""Freeze all comparisons before study runs. No feedback from outcomes into the schedule."""
import json, hashlib, random, sys, zipfile
from pathlib import Path

base = Path(sys.argv[1])
arms = ['BFS', 'DFS', 'RANDOM', 'MIX', 'NURS', 'NEAR', 'FOCUS', 'STOP', 'CUT']
cases = [json.loads(p.read_text()) for p in sorted((base / 'cases').glob('*/*.json'))]
assert len(cases) == 36
rng = random.Random(806399)
rng.shuffle(arms)
rng.shuffle(cases)
jobs = []
order = []
for i, case in enumerate(cases):
    offset = i % len(arms)
    for arm in arms[offset:]+arms[:offset]:
        jobs.append(f"{case['term']} {case['seed']} {arm} 3500")
    order.append([case['term'], case['seed']])
assert len(set(jobs)) == 324
targets = {}
with zipfile.ZipFile(base.parent / 'directions/real/usvm-real-classes-v2.zip') as z:
    for path in z.namelist():
        if path.startswith("compare/combined/main/") and path.endswith("-S/score.json"):
            r = json.loads(z.read(path))
            targets[f"{r['term']}:{r['seed']}"] = dict(initial=r['initial'], target=sorted(set(r['branches'])-set(r['initial'])))
assert len(targets) == 24 and sum(len(t['target']) for t in targets.values()) == 34
freeze = dict(arms=arms, order=order, cap=3500, targets=targets,
    primary='All 24 real cases. Retain native outcomes added by archival sequential search, then minimize mean paired steps to each gain (miss=3500) with equal weight per informative program-seed. Also report macro average by program and pooled. Do not conflate trials with independent programs.',
    secondary='Nine hard constructed and three easy cases. Require a natively verified false and record its first step. Among full-property policies prefer full retention in both panels, then inspect paired Pareto tradeoffs. STOP and CUT are coverage-only, never substitutes for a property proof. No wall-clock claims from shared replay cache.',
    exclusions='No post-run substitution. Retain failures. Original baseline uses true BFS and same feedback collector. MIX uses prior 1:1 selector and cap 4. Pilot data excluded.',
    code={p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in list(Path('.').glob('*.kt*'))+[Path('overlay.py'), Path('plan.py')]+list((base/'patched').glob('*.kt'))})
(base/'run.plan').write_text('\n'.join(jobs)+'\n')
(base/'protocol.json').write_text(json.dumps(freeze,indent=2)+'\n')
print(order[:8])
