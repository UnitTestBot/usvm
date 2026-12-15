"""Collect the paired observations, replay receipts and code. Keep the live installations out of the archive."""
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
import argparse
import json
from campaign import read, sha


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base', type=Path)
    parser.add_argument('plain', type=Path)
    args = parser.parse_args()
    base, plain = args.base, args.plain
    archive = base / 'usvm-806-batched-coverage.zip'
    files = {}
    for name in ('coverage.html','coverage.patch','results.ru.md','results.json','pairs.csv',
                 'adapter-tests.log','integrity-tests.log','node-verified.log','run.log','analyze.log','replay.log',
                 'confirmation.log', 'sandbox-failure.log',
                 'hint-first/coverage-batch.json','hint-first/build.json','hint-first/runtime.json'):
        files[name] = base / name
    for folder in ('node','campaigns','confirmation','sandbox-failure'):
        for path in (base / folder).rglob('*'):
            if path.is_file() and (path.suffix in ('.json', '.gz') or path.name == 'stderr'):
                if not any(part.startswith('tsx-') for part in path.parts):
                    files[str(path.relative_to(base))] = path
    for panel, control in (('eight', 'fast'), ('ten', 'direct_ten')):
        files['controls/'+control+'/plan.json'] = plain / control / 'plan.json'
        for job in map(json.loads, (plain / panel / 'jobs.jsonl').read_bytes().splitlines()):
            if job['arm'] != 'P':
                continue
            source = plain / control / job['label']
            for item in ('process.json','result.json','spec.json','receipt.json'):
                files['controls/'+str((source / item).relative_to(plain))] = source / item
            spec = read(source / 'spec.json')
            for module, checksum in spec['pins'].items():
                path = Path(spec['root']) / module
                if sha(path.read_bytes()) != checksum:
                    raise ValueError(module)
                files['subjects/'+panel+'/'+job['term']+'/'+module] = path
    code = Path(__file__).resolve().parent.parent
    for name in ('coverage','plain','clients','real'):
        for path in (code / name).rglob('*'):
            if path.is_file() and path.suffix in ('.py','.cjs','.js'):
                files['code/'+str(path.relative_to(code))] = path
    files['code/configure.sh'] = code / 'configure.sh'
    for path in (base / 'hint-first/runtime/arithmetic/dist/src').glob('*.js'):
        files['compiled/'+path.name] = path

    with ZipFile(archive, 'x', compression=ZIP_DEFLATED, compresslevel=6) as out:
        manifest = {}
        for name, path in sorted(files.items()):
            if Path(name).is_absolute() or '..' in Path(name).parts:
                raise ValueError(name)
            data = path.read_bytes()
            out.writestr(name, data)
            manifest[name] = sha(data)
        out.writestr('SHA256SUMS', ''.join(value+'  '+key+'\n' for key, value in manifest.items()))

    with ZipFile(archive) as z:
        for name, expected in manifest.items():
            if sha(z.read(name)) != expected:
                raise ValueError(name)
    checksum = sha(archive.read_bytes())
    archive.with_suffix('.zip.sha256').write_text(checksum+'  '+archive.name+'\n')
    print(archive, len(manifest), checksum)


if __name__ == '__main__':
    main()
