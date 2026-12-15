"""Run the selector regression suite against the actual packaged engine."""
import argparse
from pathlib import Path
import os
import subprocess
from build_hint import compile_kt

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('study', type=Path)
parser.add_argument('output', type=Path)
args = parser.parse_args()
engine = args.study.resolve() / 'engine'
work = args.output.resolve()
base = Path(__file__).resolve().parent
lib = work / 'engine/usvm-ts-pbt.jar'
cp = [lib, *(engine / 'lib' / name for name in (engine / 'classpath').read_text().splitlines() if name != lib.name and not name.startswith(("junit-", "opentest4j-")))]
cache = Path.home() / '.gradle/caches/modules-2/files-2.1'
for artifact in ['org.junit.jupiter/junit-jupiter-api/5.10.1', 'org.junit.jupiter/junit-jupiter-engine/5.10.1',
                 'org.junit.platform/junit-platform-commons/1.10.1', 'org.junit.platform/junit-platform-launcher/1.10.1',
                 'org.junit.platform/junit-platform-engine/1.10.1', 'org.jetbrains.kotlin/kotlin-test/2.1.0',
                 'org.apiguardian/apiguardian-api/1.1.2', 'org.opentest4j/opentest4j/1.3.0']:
    cp.append(next((cache / artifact).glob('*/*.jar')))

launcher = work / 'build/SelectorTests.kt'
launcher.write_text("""import java.io.PrintWriter
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener

fun main() {
    val request = LauncherDiscoveryRequestBuilder.request()
        .selectors(DiscoverySelectors.selectClass(org.usvm.ts.pbt.usvm.HintPathSelectorTest::class.java))
        .build()
    val summary = SummaryGeneratingListener()
    LauncherFactory.create().execute(request, summary)
    summary.summary.printTo(PrintWriter(System.out, true))
    summary.summary.printFailuresTo(PrintWriter(System.out, true))
    check(summary.summary.testsSucceededCount == 8L)
}
""")
classes = work / 'build/tests'
compile_kt([*sorted((base / 'hint/src/test').rglob('*.kt')), launcher], classes, cp, [lib])
subprocess.run(['java', '-cp', os.pathsep.join(map(str, [classes, *cp])), 'SelectorTestsKt'], check=True)
