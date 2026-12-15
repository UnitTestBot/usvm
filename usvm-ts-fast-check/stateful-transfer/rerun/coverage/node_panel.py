"""Paired fixed-prefix controls in Node. No JVM, c8 conversion or symbolic execution."""
import argparse
from datetime import datetime, timezone
import gzip
import json
import os
from pathlib import Path
from statistics import median
import struct
import subprocess
from tempfile import TemporaryDirectory
import time
from urllib.parse import urlsplit, unquote

from campaign import FLAG, N, digest, read, requests, save
from install_batch import ADAPTER, compiled, hashes, sha


MODES = ('direct', 'adapter', 'export', 'single', 'batch')
PROFILED = ('single', 'batch')
DRIVER = Path(__file__).with_name('direct.cjs')


def check(condition, reason):
    if not condition:
        raise ValueError(reason)


def prefix_hash(prefix):
    return sha(b''.join(struct.pack('>d', number) for xs in prefix for number in xs))


def stream_hash(result, request):
    export = result['inputExport']
    records = export['records']
    check(len(records) == N and export['verifiedSources'] == request['inputExportRequest']['sources'], 'export')
    for key in ('droppedInvocations', 'unsupportedInputs', 'pendingInvocations'):
        check(export[key] == 0, key)
    data = bytearray()
    for record in records:
        check(record['phase'] == 'generation' and record['admission'] == 'admitted'
              and record['outcome'] == 'holds' and record['input']['status'] == 'captured', 'admission')
        value = record['input']['value']
        check(value['kind'] == 'array' and len(value['elements']) == len(request['manifest']['inputs']), 'arity')
        for element in value['elements']:
            check(element['kind'] == 'number' and element['value'] == 'finite', 'number')
            data.extend(bytes.fromhex(element['bits']))
    return sha(data)


def jobs(plain):
    for panel, control in (('eight', 'fast'), ('ten', 'direct_ten')):
        items = [json.loads(line) for line in (plain / panel / 'jobs.jsonl').read_bytes().splitlines()]
        for job in items:
            if job['arm'] != 'G':
                continue
            term, seed = job['term'], job['seed']
            _, data = next(requests(plain, panel, [term], seed))
            req = json.loads(data)
            cfg, prop = req['configuration'], req['property']
            pred = dict(prop['predicate'], executionKind='sync')
            check('precondition' not in prop and prop['predicate'].get('executionKind', 'sync') == 'sync'
                  and all(p['domain']['kind'] == 'integer' for p in prop['inputs']), term)
            manifest = dict(propertyId=prop['id'], inputs=prop['inputs'], predicate=pred)
            request = dict(manifest=manifest, sourceRoots=[req['sourceRoot']], seed=seed, examples=[], numRuns=N,
                           timeoutMillis=cfg['timeoutMillis'], inputExportRequest=cfg['inputExportRequest'])

            ref, = [r for r in items if r['arm'] == 'P' and r['term'] == term and r['seed'] == seed]
            folder = plain / control / ref['label']
            raw = (folder / 'result.json').read_bytes()
            info, direct = read(folder / 'process.json'), json.loads(raw)
            check(info['exit'] == 0 and info['result'] == sha(raw) and info['request'] == ref['sha256'], 'direct pin')
            check(len(direct['prefix']) == N and direct['seed'] == seed
                  and prefix_hash(direct['prefix']) == direct['digest'], 'direct prefix')
            yield dict(panel=panel, term=term, seed=seed, node=req['nodeExecutable'], request=request,
                       reference=direct['digest'], original=sha(data))


def subject_coverage(directory, request, node, src):
    raw, = directory.glob('coverage-*-usvm.json')
    root = Path(request['sourceRoots'][0]).resolve()
    sources = {s['module'] for s in request['inputExportRequest']['sources']}
    scripts = {}
    for script in read(raw)['result']:
        url = urlsplit(script['url'])
        if url.scheme != 'file':
            continue
        path = Path(unquote(url.path))
        try:
            module = str(path.relative_to(root))
        except ValueError:
            continue
        if module in sources:
            check(module not in scripts, 'duplicate '+module)
            scripts[module] = sorted(script['functions'], key=lambda f: f['ranges'][0]['startOffset'])
    predicate = request['manifest']['predicate']['module']
    selected = {str(root / name) for name in sources - {predicate}}
    check(predicate in scripts and len(scripts) > 1, 'no subject or predicate coverage')

    # Conversion runs after the process timer, as it does for both controls.
    cmd = [node, str(src / 'admitted-statement-converter.js'), str(directory), str(root)]
    result = subprocess.run(cmd, input=json.dumps(sorted(selected)).encode(), capture_output=True,
                            timeout=15, check=True)
    branches = json.loads(result.stdout)
    lines = directory / 'admitted-statement-lines.ndjson'
    statements = [json.loads(line) for line in lines.read_bytes().splitlines()]
    statements.sort(key=lambda item: item['path'])
    files = sorted((f for f in branches['files'] if f['path'] in selected), key=lambda f: f['path'])
    check(files and statements, 'no converted coverage')
    diagnostics = [d for d in branches['diagnostics'] if d.get('path') in selected]
    return dict(admitted=int((directory / 'admitted-count.txt').read_text()), scripts=scripts,
                branches=files, statements=statements, diagnostics=diagnostics)


def measure(job, mode, adapters, out):
    adapter = adapters['batch' if mode == 'batch' else 'single']
    src = adapter / 'dist/src'
    request = dict(job['request'])
    if mode in ('adapter', 'direct'):
        del request['inputExportRequest']
    if mode in PROFILED:
        request['admittedCoverage'] = True
    env = dict(os.environ)
    for key in (FLAG, 'NODE_V8_COVERAGE', 'USVM_V8_COVERAGE_DIRECTORY'):
        env.pop(key, None)
    if mode == 'batch':
        env[FLAG] = '1'

    with TemporaryDirectory(dir=out) as tmp:
        command = [job['node']]
        if mode in PROFILED:
            command.append(str(src / 'coverage-launcher.js'))
            env['NODE_V8_COVERAGE'] = tmp
        command.extend([str(DRIVER), str(adapter)] if mode == 'direct' else [str(src / 'execution-cli.js')])
        stdin = json.dumps(request).encode()
        before = datetime.now(timezone.utc)
        start = time.monotonic_ns()
        result = subprocess.run(command, input=stdin, capture_output=True, env=env, timeout=30)
        wall = (time.monotonic_ns() - start) / 1e6
        elapsed = (datetime.now(timezone.utc) - before).total_seconds() * 1000

        evidence = dict(mode=mode, started=before.isoformat(), wallMs=wall, clockGapMs=elapsed-wall,
                        exit=result.returncode, stderr=result.stderr.decode(errors='replace'))
        if result.returncode:
            raise RuntimeError(str(evidence))
        evidence['response'] = json.loads(result.stdout)
        if mode in PROFILED:
            evidence['coverage'] = subject_coverage(Path(tmp), request, job['node'], src)
        return evidence


def inspect(job, data):
    req = job['request']
    modes = {}
    for evidence in data:
        mode, response = evidence['mode'], evidence['response']
        check(evidence['exit'] == 0, mode)
        row = dict(wallMs=evidence['wallMs'], clockGapMs=evidence['clockGapMs'])
        if mode == 'direct':
            check(response['seed'] == job['seed'] and response['node'] == 'v22.23.1'
                  and response['fastCheck'] == '4.9.0' and len(response['prefix']) == N, 'direct')
            row.update(checkMs=response['checkMs'], prefix=prefix_hash(response['prefix']))
        else:
            check(response['status'] == 'ok', str(response.get('diagnostics')))
            result = response['result']
            check(result['propertyId'] == req['manifest']['propertyId'] and result['seed'] == job['seed']
                  and result['runtimeVersion'] == 'v22.23.1' and result['status'] == 'success'
                  and result['numRuns'] == N and result['numSkips'] == result['numShrinks'] == 0, mode)
            row['executionMs'] = result['executionTimeMillis']
            if mode != 'adapter':
                row.update(prefix=stream_hash(result, req), records=digest(result['inputExport']['records']))
            if mode in PROFILED:
                check(evidence['coverage']['admitted'] == N, 'count')
                for key in ('scripts', 'branches', 'statements', 'diagnostics'):
                    row[key] = digest(evidence['coverage'][key])
        if mode != 'adapter':
            check(row['prefix'] == job['reference'], 'input mismatch: '+mode)
        modes[mode] = row
    check(modes.keys() == set(MODES) and len(data) == len(MODES), 'modes')
    check(len({modes[k]['records'] for k in ('export', 'single', 'batch')}) == 1, 'record mismatch')
    same = {k: modes['single'][k] == modes['batch'][k] for k in ('scripts', 'branches', 'statements', 'diagnostics')}
    return dict(panel=job['panel'], term=job['term'], seed=job['seed'], modes=modes, same=same,
                clockOK=all(abs(r['clockGapMs']) < 1000 for r in modes.values()))


def aggregate(rows):
    valid = [row['modes'] for row in rows if row['clockOK']]
    matched = {k: sum(r['same'][k] for r in rows) for k in rows[0]['same']}
    summary = dict(total=len(rows), matched=matched, timed=len(valid))
    if not valid:
        return summary

    summary['medianWallMs'] = {k: median(r[k]['wallMs'] for r in valid) for k in MODES}
    summary['medianDirectCheckMs'] = median(r['direct']['checkMs'] for r in valid)
    for name in ('wallMs', 'executionMs'):
        old = [r['single'][name] for r in valid]
        new = [r['batch'][name] for r in valid]
        summary[name] = dict(single=median(old), batch=median(new),
                             medianSaving=median(x-y for x, y in zip(old, new)),
                             faster=sum(x > y for x, y in zip(old, new)),
                             medianRatio=median(x/y for x, y in zip(old, new)) if min(new) else None)
    return summary


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    for name in ('original', 'candidate', 'plain', 'out'):
        ap.add_argument(name, type=Path)
    ap.add_argument('--stage', choices=['check', 'run', 'analyze'], default='run')
    ap.add_argument('--limit', type=int)
    args = ap.parse_args()
    panels = list(jobs(args.plain))[:args.limit]
    adapters = {mode: root.resolve() / ADAPTER.parent.parent
                for mode, root in zip(PROFILED, (args.original, args.candidate))}
    pins = {}
    for mode, adapter in adapters.items():
        pins[mode] = hashes(compiled(adapter / 'dist/src'))
        check(pins[mode] == read(adapter.parents[1] / 'runtime.json')['adapter'], 'runtime')
    check(sha((adapters['single'] / 'package-lock.json').read_bytes()) ==
          sha((adapters['batch'] / 'package-lock.json').read_bytes()), 'dependencies')

    plan = dict(jobs=panels, modes=list(MODES), pins=pins, driver=sha(DRIVER.read_bytes()))
    if args.stage == 'check':
        print(len(panels), digest(plan))
        return
    if args.stage == 'run':
        args.out.mkdir(parents=True)
        save(args.out / 'plan.json', plan)
    else:
        check(plan == read(args.out / 'plan.json'), 'changed plan')

    rows = []
    for i, job in enumerate(panels):
        order = MODES[i % len(MODES):] + MODES[:i % len(MODES)]
        if i % 2:
            order = order[::-1]
        path = args.out / f'{i:02}.json.gz'
        if args.stage == 'run':
            attempts = [measure(job, k, adapters, args.out) for k in order]
            path.write_bytes(gzip.compress(json.dumps(attempts).encode(), mtime=0))
        attempts = json.loads(gzip.decompress(path.read_bytes()))
        check(tuple(r['mode'] for r in attempts) == order, 'order')
        row = inspect(job, attempts)
        row['sha256'] = sha(path.read_bytes())
        rows.append(row)
        print(i, job['term'], job['seed'], row['same'], row['clockOK'], flush=True)

    report = dict(plan=digest(plan), summary=aggregate(rows), rows=rows)
    if args.stage == 'run':
        save(args.out / 'summary.json', report)
    else:
        check(report == read(args.out / 'summary.json'), 'recomputed report differs')
    print(json.dumps(report['summary'], indent=2))
    check(all(r['same'][k] for r in rows for k in ('branches', 'statements', 'diagnostics')),
          'mapped source evidence differs, inspect the individual records')


if __name__ == '__main__':
    main()
