"""Run the same frozen HINT jobs in both modes, sequentially, in paired blocks."""
import argparse
import json
from pathlib import Path
import subprocess
import sys

from campaign import read, save, sha


HERE = Path(__file__).parent


def blocks(plain):
    for panel in ('ten', 'eight'):
        directory = plain / panel
        raw = (directory / 'jobs.jsonl').read_bytes()
        if sha(raw) != read(directory / 'pins.json')['jobs']:
            raise ValueError('Changed jobs')
        seeds = {}
        for job in map(json.loads, raw.splitlines()):
            if job['arm'] == 'G':
                seeds.setdefault(job['seed'], []).append(job['term'])

        # Keep the two clients with known gains in the first block. All jobs are included.
        for seed, terms in sorted(seeds.items()):
            yield dict(panel=panel, seed=seed, terms=terms, name=f'{panel}_{seed}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('original', 'candidate', 'plain', 'out'):
        parser.add_argument(name, type=Path)
    parser.add_argument('--stage', choices=('check', 'run', 'analyze', 'replay'), required=True)
    args = parser.parse_args()
    plan = list(blocks(args.plain))
    if len(plan) != 6 or sum(len(block['terms']) for block in plan) != 54:
        raise ValueError('Expected three seeds on each of the two frozen panels')
    if args.stage == 'run':
        args.out.mkdir(parents=True)
        save(args.out / 'blocks.json', plan)
    elif args.stage != 'check' and read(args.out / 'blocks.json') != plan:
        raise ValueError('Changed block order')

    for block in plan:
        name = block['name']
        directory = args.out / name
        print(name, flush=True)
        if args.stage == 'replay':
            program = 'outcomes.py' if block['panel'] == 'ten' else 'outcomes_eight.py'
            cmd = [sys.executable, '-B', HERE / program, args.plain, directory, '--replay', directory / 'replay']
            with (directory / 'outcomes.json').open('xb') as output:
                result = subprocess.run(cmd, stdout=output)
            report = read(directory / 'outcomes.json')
            if result.returncode not in (0, 2) or not report.get('rows'):
                raise RuntimeError(name)
            print('replay', name, result.returncode, flush=True)
            continue

        command = [sys.executable, '-B', HERE / 'campaign.py', args.original, args.candidate,
                   args.plain, directory, '--stage', args.stage, '--panel', block['panel'],
                   '--seed', str(block['seed']), '--terms', *block['terms']]
        result = subprocess.run(command)
        if result.returncode == 2 and args.stage != 'check' and (directory / 'summary.json').exists():
            print(name, 'Differences or incomplete pairs retained', flush=True)
        else:
            result.check_returncode()


if __name__ == '__main__':
    main()
