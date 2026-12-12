package org.usvm.ts.pbt.usvm

import io.ksmt.solver.KSolverStatus
import kotlinx.serialization.Serializable
import org.usvm.UMachineOptions
import org.usvm.machine.TsSolverQueryEvent

/** Backend checks include initialization and retries. Elapsed time excludes translation and model decoding. */
@Serializable
data class UsvmSolverStatistics(
    val backend: String,
    val timeoutMillis: Long,
    val checks: Long,
    val elapsedNanos: Long,
    val maxCheckNanos: Long,
    val unknownChecks: Long,
    val failedChecks: Long,
    val unresolvedPredicates: Long,
    val firstUnresolved: UsvmUnresolvedPredicate?,
    val inputRetries: UsvmInputRetryStatistics? = null,
    /** Effective machine limit after campaign reserves. Absent in older artifacts. */
    val symbolicTimeoutMillis: Long? = null,
    val useSoftConstraints: Boolean? = null,
    /** Includes unresolved predicate queries. Do not add these counts together. */
    val unresolvedHardQueries: Long? = null,
)

/** Half-open interval of zero-based SMT checks for the first unresolved predicate, possibly empty. */
@Serializable
data class UsvmUnresolvedPredicate(
    val stateId: UInt,
    val startCheck: Long,
    val endCheckExclusive: Long,
)

internal class SolverChecks {
    var total = 0L
        private set

    var unresolvedPredicates = 0L
        private set

    var unresolvedHardQueries = 0L
        private set

    fun unresolvedHardQuery() {
        unresolvedHardQueries++
    }

    private var elapsed = 0L
    private var longest = 0L
    private var unknown = 0L
    private var failures = 0L
    private var firstUnresolved: UsvmUnresolvedPredicate? = null

    fun record(event: TsSolverQueryEvent) {
        total++
        elapsed += event.elapsedNanos
        longest = maxOf(longest, event.elapsedNanos)
        if (event.status == KSolverStatus.UNKNOWN) unknown++
        if (event.failure != null) failures++
    }

    fun unresolved(stateId: UInt, previousChecks: Long) {
        unresolvedPredicates++
        if (firstUnresolved == null) {
            firstUnresolved = UsvmUnresolvedPredicate(
                stateId = stateId,
                startCheck = previousChecks,
                endCheckExclusive = total,
            )
        }
    }

    fun snapshot(options: UMachineOptions, retries: UsvmInputRetryStatistics? = null) = UsvmSolverStatistics(
        backend = options.solverType.name,
        timeoutMillis = options.solverTimeout.inWholeMilliseconds,
        checks = total,
        elapsedNanos = elapsed,
        maxCheckNanos = longest,
        unknownChecks = unknown,
        failedChecks = failures,
        unresolvedPredicates = unresolvedPredicates,
        firstUnresolved = firstUnresolved,
        inputRetries = retries,
        symbolicTimeoutMillis = options.timeout.inWholeMilliseconds,
        useSoftConstraints = options.useSoftConstraints,
        unresolvedHardQueries = unresolvedHardQueries,
    )
}
