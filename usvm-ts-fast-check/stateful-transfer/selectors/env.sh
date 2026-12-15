# Build from a fresh working copy of selectors/base and selectors/cases.
# The verified evidence and runtime archives share the same extraction root.
set -eu
bundle=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
D=${STUDY_DIR:-"$bundle/selectors"}
RT=${USVM_RUNTIME:-"$bundle/engine"}
E=${USVM_ENGINE:-"$RT/lib"}
export ETS_FRONTEND_DIR=${ETS_FRONTEND_DIR:-"$RT/frontend"}
export ETS_IR_PROVIDER=ts-frontend
if [ -n "${STUDY_JAVA_HOME:-}" ]; then
    export JAVA_HOME="$STUDY_JAVA_HOME"
fi
if [ -n "${JAVA_HOME:-}" ]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi
export TMPDIR="$D/tmp"
mkdir -p "$TMPDIR"
unset ARKANALYZER_DIR
