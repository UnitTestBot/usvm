package org.usvm

import kotlin.time.Duration

/** Time limits for one input and for the entire pending queue, respectively. */
data class ConcreteExecutionOptions(
    val timeout: Duration,
    val totalTimeout: Duration,
)

/**
 * Chooses the concrete time limits once after symbolic observers stop, before draining the queue.
 * The machine enforces its deadline and configured upper bounds. A non-positive limit skips replay.
 */
fun interface UConcreteExecutionStrategy {
    fun configure(
        result: UMachineRunResult,
        remainingTime: Duration,
        options: UMachineOptions,
    ): ConcreteExecutionOptions

    companion object {
        val Default = UConcreteExecutionStrategy { _, remainingTime, options ->
            val available = if (remainingTime.isInfinite()) options.concreteExecutionReserve else remainingTime
            ConcreteExecutionOptions(
                timeout = options.concreteExecutionTimeout,
                totalTimeout = options.concreteExecutionTotalTimeout ?: available,
            )
        }
    }
}
