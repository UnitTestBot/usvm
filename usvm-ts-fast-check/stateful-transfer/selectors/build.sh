#!/bin/bash
source "$(dirname "$0")/env.sh"
cd "$(dirname "$0")"
python3 overlay.py "$D"
G="$HOME/.gradle/caches/modules-2/files-2.1"
COMP=$(echo "$G"/org.jetbrains.kotlin/kotlin-compiler-embeddable/2.1.0/*/*.jar)
TROVE=$(find "$G"/org.jetbrains.intellij.deps/trove4j -name '*.jar' | head -1)
CP=$(python3 - "$E" "$RT" <<'PY'
import sys, pathlib
e=pathlib.Path(sys.argv[1])
runtime = pathlib.Path(sys.argv[2])
if e == runtime / "lib" and (runtime / "classpath").exists():
    jars = [e / name for name in (runtime / "classpath").read_text().splitlines()]
else:
    jars = sorted(e.glob("*.jar"))
    jars.extend(p for p in sorted((runtime / "lib").glob("*.jar")) if not (e / p.name).exists())
assert jars and all(p.is_file() for p in jars)
print(':'.join(map(str, jars)))
PY
)
echo "$CP" > "$D/classpath"
mkdir -p "$D/bin"
java -Xmx1350m -XX:ActiveProcessorCount=3 -cp "$COMP:$TROVE:$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 11 -module-name usvm-ts -cp "$CP" "-Xfriend-paths=$E/usvm-ts-pbt.jar,$E/usvm-ts.jar,$E/usvm-ts-fast-check.jar" -d "$D/bin" Study.kt "$D"/patched/*.kt
