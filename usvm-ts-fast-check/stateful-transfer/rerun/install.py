"""Install the experiment runtime locally without changing the frozen reference or global JVM options."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def check(base, paths):
    for name, digest in paths.items():
        assert sha(base / name) == digest, name


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('build', type=Path)
    parser.add_argument('original', type=Path)
    parser.add_argument('manifest', type=Path)
    parser.add_argument('--dest', type=Path, default=Path(__file__).resolve().parents[3] / '.gradle/pbt-runtimes/hint-806')
    args = parser.parse_args()
    assert __debug__
    original = args.original.resolve()
    built = json.loads((args.build / 'build.json').read_bytes())
    expected = json.loads(args.manifest.read_bytes())
    assert built['default'] == 'HINT'
    assert all(built['base'][k] == expected['engine'][k] for k in built['base'])
    check(args.build / 'engine', built['updated'])
    check(original / 'engine', expected['engine'])
    check(original / 'runtime/lib', expected['libraries'])
    check(original / 'runtime/arithmetic/dist/src', expected['adapter'])
    check(original / 'frontend/dist', expected['frontend'])
    check(original / 'frontend/dist', expected['declarations'])

    dest = args.dest.resolve()
    dest.mkdir(parents=True, exist_ok=False)
    shutil.copytree(original / 'runtime', dest / 'runtime', symlinks=True)
    shutil.copytree(original / 'frontend', dest / 'frontend', symlinks=True)
    shutil.copytree(original / 'engine', dest / 'engine')
    shutil.copyfile(args.build / 'engine/usvm-ts-pbt.jar', dest / 'engine/usvm-ts-pbt.jar')
    shutil.copyfile(args.build / 'build.json', dest / 'build.json')
    expected['engine'].update(built['updated'])
    check(dest / 'engine', expected['engine'])
    (dest / 'runtime.json').write_text(json.dumps(expected, indent=2) + '\n')
    print(dest)


if __name__ == '__main__':
    main()
