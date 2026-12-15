#!/usr/bin/env bash
# Start with the existing, pinned inputs. Each output directory represents one new series.
set -euo pipefail
cd "$(dirname "$0")"
source ./configure.sh
base=${1:?Path to the original study root}
out=${2:?Path to the new output root}
stage=${3:?Study stage}
support=${4:-}
study="$base/selectors"
archive="$base/directions/real"
deps="$base/selector-audit"
node=$(command -v node)
python=${STUDY_PYTHON:-python3}
export OPENBLAS_NUM_THREADS=1
mkdir -p "$out"
if [ "$stage" = init ]; then
    test ! -e "$out/engine"
    mkdir "$out/engine"
    cp "$USVM_ENGINE"/usvm-*.jar "$out/engine/"
    cp "$USVM_ENGINE/../build.json" "$out/build.json"
fi
"$python" -B - "$out" "$USVM_ENGINE" <<'PY'
import hashlib, json, sys
from pathlib import Path
work, engine = map(Path, sys.argv[1:])
build = json.loads((work / 'build.json').read_text())
assert __debug__ and build['default'] == 'HINT'
for name, expected in build['updated'].items():
    for folder in [work / 'engine', engine]:
        assert hashlib.sha256((folder / name).read_bytes()).hexdigest() == expected
PY
case "$stage" in
    init)
        test -f "$support"
        "$python" -B real/prepare.py "$archive/usvm-real-classes-v2.zip" "$out/real" --deps "$deps" --node "$node" --libraries "$support"
        "$python" -B real/extra.py "$archive/usvm-real-classes-v2.zip" "$out/real" "$out/real-extra" --deps "$deps"
        "$python" -B clients/prepare.py "$archive/usvm-pbt-study.zip" "$support" "$out/clients" --node "$node"
        "$python" -B clients/prepare.py "$archive/usvm-pbt-study.zip" "$support" "$out/matched-clients" --node "$node" --paired
        "$python" -B clients/prepare.py "$archive/usvm-pbt-study.zip" "$support" "$out/external-clients" --node "$node" --external-deps "$deps"
        ;;
    controls)
        "$python" -B real/controls.py "$archive/usvm-real-classes-v2.zip" "$study/engine" "$out/real-controls" --node "$node" --deps "$deps"
        ;;
    selectors)
        for batch in run components hint ranges; do
            name=$batch
            if [ "$batch" = run ]; then name=primary; fi
            "$python" -B "$study/recheck/stateful-transfer/selectors/run_engine.py" "$batch" "$out/selectors/$name"
        done
        "$python" -B replay_steps.py "$study" "$out"
        ;;
    directions)
        "$python" -B directions/run.py all "$out/directions" --reference "$base/directions"
        ;;
    latency)
        "$python" -B directions/latency.py all "$out/latency" --reference "$base/directions"
        ;;
    latency-original)
        "$python" -B directions/latency.py all "$out/latency-original" --reference "$base/directions" --original-replay
        ;;
    real|real-extra)
        set --
        if [ -n "${LIMIT:-}" ]; then set -- --limit "$LIMIT"; fi
        "$python" -B real/run.py "$out/$stage" "$study/engine" --keep-going "$@"
        ;;
    real-report)
        "$python" -B real/analyze.py "$archive/usvm-real-classes-v2.zip" "$out/real" "$out/real-report" --controls "$out/real-controls" --deps "$deps" --node "$node"
        ;;
    real-extra-report)
        "$python" -B real/extra_analysis.py "$archive/usvm-real-classes-v2.zip" "$out/real" "$out/real-extra" "$out/$stage" \
            --primary-report "$out/real-report" --controls "$out/real-controls" --deps "$deps" --node "$node"
        ;;
    policy)
        "$python" -B real/policy.py "$base" "$out" --stage "${PHASE:-all}"
        ;;
    clients|matched-clients|external-clients)
        workers=3
        if [ "$stage" = external-clients ]; then workers=1; fi
        set --
        if [ -n "${LIMIT:-}" ]; then set -- --limit "$LIMIT"; fi
        "$python" -B clients/run.py "$out/$stage" "$study/engine" --workers "$workers" "$@"
        ;;
    clients-report|matched-clients-report)
        "$python" -B clients/analyze.py "$archive/usvm-pbt-study.zip" "$out/${stage%-report}" "$study/engine" "$out/$stage" --node "$node"
        ;;
    external-clients-report)
        "$python" -B clients/analyze_external.py "$archive/usvm-pbt-study.zip" "$out/external-clients" "$study/engine" "$out/$stage" --node "$node"
        ;;
    pilot)
        "$python" -B legacy/pilot.py "$out/pilot" --reference "$base" --stage "${PHASE:-all}"
        ;;
    comparison|continuation|properties)
        "$python" -B legacy/run.py "$stage" "$out/$stage" --reference "$base" --stage "${PHASE:-all}"
        ;;
    *) echo 'Unknown study stage' >&2; exit 2 ;;
esac
