"""Build a guided HINT engine from the pinned #785 classpath and archived source file."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import zipfile
import os


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def compile_kt(sources, target, classpath, friends):
    cache = Path.home() / '.gradle/caches/modules-2/files-2.1'
    compiler = next(cache.glob('org.jetbrains.kotlin/kotlin-compiler-embeddable/2.1.0/*/*.jar'))
    trove = next(cache.glob('org.jetbrains.intellij.deps/trove4j/*/*/*.jar'))
    java = str(Path(os.environ['JAVA_HOME']) / 'bin/java')
    options = ['-Xmx1350m', '-XX:ActiveProcessorCount=2', '-cp', os.pathsep.join(map(str, [compiler, trove, *classpath]))]
    command = [java, *options, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect',
               '-jvm-target', '11', '-module-name', 'usvm-ts-pbt', '-cp', os.pathsep.join(map(str, classpath)),
               '-Xfriend-paths=' + ','.join(map(str, friends)), '-d', str(target)]
    subprocess.run(command + list(map(str, sources)), check=True)


def package(jar, output, classes):
    entries = {str(p.relative_to(classes)): p for p in classes.rglob('*.class')}
    assert any(name.endswith('/HintPathSelector.class') for name in entries)
    assert any(name.endswith('/UsvmEdgeGuidance.class') for name in entries)
    with zipfile.ZipFile(jar) as base, zipfile.ZipFile(output, 'x') as result:
        for name in base.namelist():
            if name not in entries:
                result.writestr(base.getinfo(name), base.read(name))
        for name, file in sorted(entries.items()):
            result.writestr(zipfile.ZipInfo(name), file.read_bytes(), compress_type=zipfile.ZIP_DEFLATED)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('study', type=Path, help='Original selector archive directory with base and engine')
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    root = args.study.resolve()
    work = args.output.resolve()
    source = Path(__file__).resolve().parent / 'hint'
    engine = root / 'engine'
    dependencies = [engine / 'lib' / line for line in (engine / 'classpath').read_text().splitlines()]
    jar = engine / 'lib/usvm-ts-pbt.jar'
    targets = ['usvm-core.jar', 'usvm-ts.jar', 'usvm-ts-pbt.jar', 'usvm-ts-fast-check.jar']
    current = {name: sha(engine / 'lib' / name) for name in targets}
    hashes = root / 'engine.json'
    if not hashes.is_file():
        hashes = root / 'evidence/selectors/engine.json'
    assert current == json.loads(hashes.read_text())
    guide = root / 'base/UsvmEdgeGuidance.kt'
    assert sha(guide) == '54b2cd8de3e0aa7f1e195f6c0abf0d26ed00ab4bfbdb4747cb836c0ae63a3b03'

    tree = work / 'build'
    relative = Path('src/main/kotlin/org/usvm/ts/pbt/usvm')
    directory = tree / 'usvm-ts-pbt' / relative
    directory.mkdir(parents=True, exist_ok=False)
    shutil.copyfile(guide, directory / guide.name)
    patch = source / 'UsvmEdgeGuidance.patch'
    subprocess.run(['git', 'apply', '--whitespace=error', str(patch)], cwd=tree, check=True)
    shutil.copyfile(source / relative / 'HintPathSelector.kt', directory / 'HintPathSelector.kt')
    classes = tree / 'classes'
    compile_kt(sorted(directory.glob('*.kt')), classes, dependencies, [jar, engine / 'lib/usvm-ts.jar'])

    dest = work / 'engine'
    dest.mkdir(exist_ok=False)
    package(jar, dest / jar.name, classes)
    for name in targets:
        if name != jar.name:
            shutil.copyfile(engine / 'lib' / name, dest / name)
    pins = dict(base=current, updated={name: sha(dest / name) for name in targets},
                sources={f.name: sha(f) for f in directory.glob('*.kt')}, patch=sha(patch), default='HINT')
    (work / 'build.json').write_text(json.dumps(pins, indent=2) + '\n')
    print(pins['updated'])


if __name__ == '__main__':
    main()
