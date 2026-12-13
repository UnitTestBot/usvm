package org.usvm.machine

import org.usvm.UPathSelector
import org.usvm.machine.state.TsState
import org.usvm.statistics.UMachineObserver

/**
 * Collects unfinished inputs without changing the machine's ordinary witness collection.
 *
 * Install this as the interpreter observer and pass [createMachineObserver] as the machine observer factory.
 * Call [collectRemainingStates] after a successful analysis, while the machine is still open. Queue extraction
 * is deferred because `onMachineStopped` also runs on exceptional exits. When concrete execution is enabled,
 * only states left in the queue after that phase are available to this observer.
 * No additional execution steps or satisfiability checks are performed for queued states.
 * Failed-step snapshots retain [TsState.engineFailureReason] and are not completed program results.
 */
class TsStoppedStatesObserver(
    private val consumeState: (TsState) -> Unit,
) : TsInterpreterObserver {
    private var pathSelector: UPathSelector<TsState>? = null
    private var machineStopped: Boolean = false
    private var emissionFailure: Throwable? = null

    fun createMachineObserver(pathSelector: UPathSelector<TsState>): UMachineObserver<TsState> {
        this.pathSelector = pathSelector
        machineStopped = false
        emissionFailure = null

        return object : UMachineObserver<TsState> {
            override fun onMachineStopped() {
                machineStopped = true
            }

            override fun onStateTerminated(state: TsState, stateReachable: Boolean) {
                val isStoppedPrefix = stateReachable && state.unsupportedReason != null
                val isFailedPrefix = state.engineFailureReason != null
                if (isStoppedPrefix || isFailedPrefix) {
                    consumeState(state.clone())
                }
            }
        }
    }

    override fun onPathStopped(state: TsState, reason: String) {
        // Unknown-call observation must not interrupt fallback pruning; report sink failures on completion.
        val emission = runCatching {
            val prefix = state.clone()
            prefix.unsupportedReason = reason
            consumeState(prefix)
        }
        val failure = emission.exceptionOrNull()
        if (failure != null && emissionFailure == null) {
            emissionFailure = failure
        }
    }

    fun collectRemainingStates() {
        val failure = emissionFailure
        if (failure != null) {
            throw failure
        }

        val selector = pathSelector ?: return
        check(machineStopped) { "Collect queued states only after successful machine analysis" }

        selector.drain().forEach(consumeState)
    }
}
