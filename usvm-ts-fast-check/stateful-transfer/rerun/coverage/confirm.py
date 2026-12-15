"""Repeat the two previously identified gains using the direct 18 s Node control."""
import argparse
from pathlib import Path
import sys

from campaign import CLIENTS, read, sha

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'plain'))
import direct_ten as direct


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('plain', type=Path)
    parser.add_argument('base', type=Path)
    args = parser.parse_args()
    if not __debug__:
        raise ValueError('Run without -O')
    plain, base = args.plain.resolve(), args.base.resolve()
    root = plain.parents[1]
    source = plain.parent / 'matched-clients'
    engine = root / 'selectors/engine'
    work = plain / 'ten'
    out = base / 'confirmation'
    jobs, _, node, hint = direct.verify(source, engine)
    saved = read(plain / 'direct_ten/plan.json')
    with direct.opened(root / 'directions/real/usvm-pbt-study.zip') as z:
        entries = list(direct.pairs(z, source, work, jobs, node))
        program = direct.make_driver(z)
        assert [j for j, *_ in entries] == saved['jobs'] and sha(program) == saved['driver']
        selected = [e for e in entries if e[0]['term'] in CLIENTS]
        assert len(selected) == 6
        direct.frozen(out / 'plan.json', dict(saved, jobs=[e[0] for e in selected], selection='two prior gains'))
        with direct.checker(z, out) as (checks, script):
            driver = script.parent / 'direct.cjs'
            driver.write_bytes(program)
            for job, spec, *_ in selected:
                direct.collect(job, spec, engine / 'arithmetic', out, driver, node)
            scores = []
            for entry in selected:
                row = direct.analyze_one(entry, work, out, node, engine, checks, script, hint)
                reference = read(base / 'campaigns' / ('ten_'+str(row['seed'])) / 'outcomes.json')
                matched = reference['rows'][row['term']]['candidate']
                assert row['checked'] and row['prefix'] == matched['prefix']
                assert row['prefixBranches'] == matched['prefixBranches']
                row.update(hybrid=matched['branches'], hybridHit=matched['hit'])
                scores.append(row)
                print(row['term'], row['seed'], row['counts']['pbt'], row['hit'], row['hybridHit'])
            direct.frozen(out / 'runs.json', scores)


if __name__ == '__main__':
    main()
