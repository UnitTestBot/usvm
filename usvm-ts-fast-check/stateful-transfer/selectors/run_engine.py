"""Repeat a recorded plan or a single arm with the optional macOS ARM64 engine archive."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('batch', choices=['run', 'components', 'hint', 'ranges'])
    parser.add_argument('output', type=Path, help='New directory for raw results')
    parser.add_argument('--arm', help='Only this arm in its original order')
    parser.add_argument('--limit', type=int, help='Maximum number of jobs for a functional check')
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    engine = root / 'engine'
    records = root / 'selectors'
    if args.batch != 'run':
        records = records / args.batch
    jobs = (records / (args.batch + '.plan')).read_text().splitlines()
    if args.arm:
        jobs = [line for line in jobs if line.split()[2] == args.arm]
    if args.limit is not None:
        assert args.limit > 0
        jobs = jobs[:args.limit]
    if not jobs:
        raise ValueError('No such arm for this batch')
    assert __debug__
    for line in (engine / 'SHA256SUMS').read_text().splitlines():
        checksum, name = line.split('  ', 1)
        assert hashlib.sha256((engine / name).read_bytes()).hexdigest() == checksum, name

    javahome = os.environ.get('JAVA_HOME')
    java = Path(javahome) / 'bin/java' if javahome else 'java'
    node = subprocess.check_output(['node', '-v']).strip()
    if node != b'v22.23.1':
        raise RuntimeError('Use Node v22.23.1 to match the archived coverage provenance')
    base = args.output.resolve()
    base.mkdir(parents=True, exist_ok=False)
    cases = records / 'cases' if args.batch == 'ranges' else root / 'selectors/cases'
    shutil.copytree(cases, base / 'cases')
    (base / 'jobs.plan').write_text('\n'.join(jobs) + '\n')
    tmp = base / 'tmp'
    tmp.mkdir()
    env = dict(os.environ, TMPDIR=str(tmp), ETS_IR_PROVIDER='ts-frontend', ETS_FRONTEND_DIR=str(engine / 'frontend'))
    env.pop('ARKANALYZER_DIR', None)
    cp = [engine / args.batch / 'bin'] + [engine / 'lib' / name for name in (engine / 'classpath').read_text().splitlines()]
    command = [java, '-XX:ActiveProcessorCount=2', '-Xmx1800m', f'-Djava.io.tmpdir={tmp}',
               f'-Dorg.usvm.ts.pbt.fastcheck.runtime={engine / "arithmetic"}',
               '-cp', os.pathsep.join(map(str, cp)), 'org.usvm.ts.pbt.usvm.StudyKt',
               base, 'jobs.plan', 'output.jsonl']
    with (base / 'output.log').open('wb') as log:
        subprocess.run(command, env=env, cwd=engine, check=True, stdout=log, stderr=subprocess.STDOUT)
    assert len((base / 'output.jsonl').read_text().splitlines()) == len(jobs)
    print(f'Completed {len(jobs)} jobs in {base}')


if __name__ == '__main__':
    main()
