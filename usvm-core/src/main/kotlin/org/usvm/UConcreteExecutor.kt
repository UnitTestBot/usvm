package org.usvm

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Replays the entry point from a pending state's input model. A pending state has no symbolic result.
 * The executor owns its concrete results and must not retain the state after [execute] returns.
 *
 * Calls are sequential, on the analysis thread. Respect coroutine cancellation and pass the timeout
 * to the native runner. Use interruptible IO for blocking calls. Failures other than expiry of the
 * machine's timeout propagate to the caller.
 */
fun interface UConcreteExecutor<in State> {
    suspend fun execute(state: State, timeout: Duration)
}

private val UMachineOptions.concreteExecutionLimit: Duration
    get() = concreteExecutionTotalTimeout ?: Duration.INFINITE

private val UMachineOptions.concreteExecutionEnabled: Boolean
    get() = executeRemainingStates &&
        concreteExecutionTimeout.isPositive() &&
        concreteExecutionLimit.isPositive()

/** Leave time for replay without taking more than half of a finite search budget. */
fun UMachineOptions.forSymbolicExecution(executor: UConcreteExecutor<*>?): UMachineOptions {
    if (executor == null || !concreteExecutionEnabled) return this
    if (timeout.isInfinite() || !timeout.isPositive()) return this

    val reserve = minOf(concreteExecutionReserve, concreteExecutionLimit, timeout / 2)
    if (!reserve.isPositive()) return this

    return copy(timeout = timeout - reserve)
}

internal fun <State : UState<*, *, *, *, *, State>> UConcreteExecutor<State>.executePendingStates(
    pathSelector: UPathSelector<State>,
    options: UMachineOptions,
    machineStarted: TimeMark,
    result: UMachineRunResult,
    strategy: UConcreteExecutionStrategy,
) {
    if (!options.concreteExecutionEnabled) return

    val started = TimeSource.Monotonic.markNow()
    val remainingTime = options.timeout - machineStarted.elapsedNow()
    if (!remainingTime.isPositive()) return

    val configuration = strategy.configure(result, remainingTime, options)
    val budget = minOf(remainingTime, options.concreteExecutionLimit, configuration.totalTimeout)
    val perInputTimeout = minOf(options.concreteExecutionTimeout, configuration.timeout)
    if (!perInputTimeout.isPositive() || started.elapsedNow() >= budget) return

    runBlocking {
        val pending = pathSelector.drain().iterator()
        while (started.elapsedNow() < budget && pending.hasNext()) {
            val state = pending.next()
            // Forking without the solver can leave states without a known satisfying assignment.
            if (state.models.isEmpty()) continue

            val timeout = minOf(perInputTimeout, budget - started.elapsedNow())
            if (!timeout.isPositive()) break

            withTimeoutOrNull(timeout) {
                execute(state, timeout)
            }
        }
    }
}
