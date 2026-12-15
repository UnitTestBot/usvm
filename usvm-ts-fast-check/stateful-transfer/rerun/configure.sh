# Source this file in a shell running the #806 experiments.
hint_base=$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/../../.." && pwd)
hint_runtime="${HINT_RUNTIME_DIR:-$hint_base/.gradle/pbt-runtimes/hint-806}"
if [ ! -f "$hint_runtime/engine/usvm-ts-pbt.jar" ] || [ ! -f "$hint_runtime/build.json" ]; then
    printf '%s\n' 'Install the pinned HINT bundle with install.py first.' >&2
    return 1
fi

hint_java="${HINT_JAVA_HOME:-${JAVA_HOME:-}}"
if [ -z "$hint_java" ] || [ ! -x "$hint_java/bin/java" ]; then
    printf '%s\n' 'Set HINT_JAVA_HOME or JAVA_HOME to the pinned JDK 11 directory.' >&2
    return 1
fi

export USVM_ENGINE="$hint_runtime/engine"
export USVM_RUNTIME="$hint_runtime/runtime"
export ETS_FRONTEND_DIR="$hint_runtime/frontend"
export ETS_IR_PROVIDER=ts-frontend
export JAVA_HOME="$hint_java"
export PATH="$JAVA_HOME/bin:${HINT_NODE_BIN:+$HINT_NODE_BIN:}$PATH"
unset ARKANALYZER_DIR INTERVALTREE_DEBUG
unset hint_base hint_runtime hint_java
