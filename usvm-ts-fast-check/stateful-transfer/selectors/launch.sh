#!/bin/bash
source "$(dirname "$0")/env.sh"
cd "$RT"
exec java -XX:ActiveProcessorCount=2 -Xmx1800m "-Djava.io.tmpdir=$TMPDIR" "-Dorg.usvm.ts.pbt.fastcheck.runtime=$RT/arithmetic" -cp "$D/bin:$(cat "$D/classpath")" org.usvm.ts.pbt.usvm.StudyKt "$D" "$@"
