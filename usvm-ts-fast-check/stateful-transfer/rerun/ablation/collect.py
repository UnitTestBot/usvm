"""Balanced, single-process comparison on fixed, independent integer generators."""
import argparse
from collections import Counter
from datetime import datetime, timezone
import json
import os
from pathlib import Path
from random import Random
import signal
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'coverage'))
try:
    from campaign import FLAG, frozen_engine, read, requests, save, sha, verify_runtime
finally:
    sys.path.pop(0)

MODES = dict(U='SYMBOLIC_ONLY', S='SEQUENTIAL', F='COVERAGE_FEEDBACK', G='COVERAGE_FEEDBACK')
ORDERS = dict(ten=('USG','SGU','GUS','GSU','SUG','UGS'), eight=('USGF','SFUG','FGSU','GUFS'))
BUSY = {'java','node','kotlinc','gradle','javac','npm','vite','tsc','clang'}


def transform(raw, arm):
    if arm == 'G':
        return raw
    data = json.loads(raw)
    data['mode'] = MODES[arm]
    for field in ('prioritizeNativeReplay', 'skipKnownPbtInputs', 'maxApproachReroutesPerGoal'):
        data.pop(field, None)
    if arm in ('U','S'):
        del data['statementCoverageFeedback']
    if arm == 'U':
        del data['pbtAllocationMillis']
    return (json.dumps(data, sort_keys=True, indent=2) + '\n').encode()


def schedule(plain):
    rng = Random(806)
    cases = []
    for panel, orders in ORDERS.items():
        jobs = [json.loads(line) for line in (plain / panel / 'jobs.jsonl').read_bytes().splitlines()]
        terms = sorted({j['term'] for j in jobs})
        seeds = sorted({j['seed'] for j in jobs})
        for i, term in enumerate(terms):
            for n, seed in enumerate(seeds):
                if panel == 'ten':
                    index = (i // 2 + n) % 3 + 3 * (i % 2)
                else:
                    index = (i + n) % 4
                _, raw = next(requests(plain, panel, [term], seed))
                cases.append((panel, term, seed, orders[index], raw))
    if len(cases) != 54:
        raise ValueError('Unexpected client schedule')
    rng.shuffle(cases)
    for block, (panel, term, seed, order, raw) in enumerate(cases):
        for pos, arm in enumerate(order):
            data = transform(raw, arm)
            yield dict(panel=panel, term=term, seed=seed, arm=arm, mode=MODES[arm], block=block,
                       position=pos, label=f'{panel}/{term}/{seed}/{arm}', requestSha256=sha(data)), data


def load_sample(owner):
    proc = subprocess.run(['ps', '-A', '-o', 'pid=,ppid=,pcpu=,comm='], text=True, capture_output=True)
    if proc.returncode:
        return None
    tree = {}
    for line in proc.stdout.splitlines():
        parts = line.split(maxsplit=3)
        if len(parts) == 4:
            pid, parent, cpu, command = parts
            tree[int(pid)] = (int(parent), float(cpu.replace(',', '.')), Path(command).name)

    def owned(pid):
        while pid > 1 and pid in tree:
            if pid == owner:
                return True
            pid = tree[pid][0]
        return False

    others = [(cpu, name) for pid, (_, cpu, name) in tree.items() if cpu >= 8 and not owned(pid)]
    return sum(cpu for cpu, _ in others) >= 300 or any(name in BUSY for _, name in others)


def run(folder, job, data, java, engine, cp, runtime):
    request = folder / 'request.json'
    artifact = folder / 'campaign.json'
    node = Path(json.loads(data)['nodeExecutable'])
    command = [str(java), '-Xmx1350m', f'-Dorg.usvm.ts.pbt.fastcheck.runtime={runtime}/runtime/arithmetic',
               f'-Djava.io.tmpdir={folder}', '-cp', cp, 'org.usvm.ts.pbt.cli.FastCheckCliKt',
               'campaign-file', str(request), str(artifact)]
    env = dict(os.environ, TMPDIR=str(folder), ETS_IR_PROVIDER='ts-frontend', ETS_FRONTEND_DIR=str(engine/'frontend'),
               PATH=str(node.parent) + os.pathsep + os.environ['PATH'])
    env[FLAG] = '1'
    env.pop('ARKANALYZER_DIR', None)
    record = dict(job, batch=env[FLAG], exit=None, watchdog=False, samples=0, flags=0, loadUnavailable=0,
                  started=datetime.now(timezone.utc).isoformat())
    start = time.monotonic()
    with (folder / 'stderr').open('xb') as log:
        proc = subprocess.Popen(command, cwd=engine, env=env, stderr=log, stdout=subprocess.DEVNULL,
                                start_new_session=True)
        while proc.poll() is None:
            flag = load_sample(proc.pid)
            record['samples'] += 1
            record['flags'] += int(flag is True)
            record['loadUnavailable'] += int(flag is None)
            if time.monotonic() - start >= 40:
                record['watchdog'] = True
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                proc.wait()
                break
            try:
                proc.wait(timeout=0.8)
            except subprocess.TimeoutExpired:
                pass
        record['exit'] = proc.returncode
    record.update(wallMs=round((time.monotonic()-start)*1000), finished=datetime.now(timezone.utc).isoformat())
    if artifact.is_file():
        record['campaignSha256'] = sha(artifact.read_bytes())
    save(folder / 'process.json', record)
    return record


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    for arg in ('plain','runtime','out'):
        ap.add_argument(arg, type=Path)
    ap.add_argument('--stage', choices=['init','run','check'], required=True)
    args = ap.parse_args()
    plain, runtime, base = (p.resolve() for p in (args.plain, args.runtime, args.out))
    java = Path(os.environ['JAVA_HOME']) / 'bin/java'
    manifest = verify_runtime(runtime, java, batch=True)
    items = list(schedule(plain))
    plan = dict(hintSha256=manifest['engine']['usvm-ts-pbt.jar'], adapter=manifest['adapter'],
                jobs=[j for j, _ in items], java=manifest['java'], batch=True, shuffleSeed=806)
    engine, cp = frozen_engine(plain, plan)
    if len(items) != 186:
        raise ValueError('Expected 186 trials')
    if args.stage == 'init':
        base.mkdir(parents=True)
        save(base/'plan.json', plan)
        for job, raw in items:
            folder = base/job['label']
            folder.mkdir(parents=True)
            (folder/'request.json').write_bytes(raw)
        print(Counter((j['panel'],j['arm'],j['position']) for j,_ in items))
        return
    if read(base/'plan.json') != plan:
        raise ValueError('Changed experiment plan')
    for number, (job, raw) in enumerate(items, start=1):
        folder = base / job['label']
        if (folder/'request.json').read_bytes() != raw:
            raise ValueError(job)
        if args.stage == 'run' and not (folder/'process.json').exists():
            if (base/'STOP').exists():
                return
            run(folder, job, raw, java, engine, cp, runtime)
        proc = read(folder/'process.json')
        if not all(proc[k] == v for k,v in job.items()) or proc['batch'] != '1':
            raise ValueError('Changed process')
        result = {}
        if 'campaignSha256' in proc:
            body = (folder/'campaign.json').read_bytes()
            if proc['campaignSha256'] != sha(body):
                raise ValueError('Changed result')
            result = json.loads(body)['result']
        print(number, job['label'], proc['exit'], proc['wallMs'], proc['flags'], result.get('stop'),
              (result.get('symbolic') or {}).get('status'), flush=True)
        if number < 6 and not result:
            raise RuntimeError(f'No campaign on startup: {folder}')
    print('Verified', len(items), flush=True)


if __name__ == '__main__':
    main()
