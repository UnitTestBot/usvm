package org.usvm.machine

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.model.EtsStmtLocation
import org.usvm.UBoolExpr
import org.usvm.UPathSelector
import org.usvm.algorithms.bfsTraversal
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.state.TsState
import org.usvm.ps.BfsPathSelector
import org.usvm.ps.ConstantTimeFairPathSelector
import org.usvm.statistics.CoverageStatistics

/** Final disposition of a pre-model snapshot in a single analysis. */
enum class TsDeferredFreshStatus {
    /** The model did not produce a successor eligible for deferral. */
    REJECTED,

    /** Still eligible when the machine stopped. */
    PENDING,

    /** No uncovered downstream goal remained. */
    SKIPPED,

    /** The selected alternative did not pass its model's domain check. */
    GUARD_FAILED,

    /** Selected for an opaque call, with its domain check satisfied. */
    RESUMED,
}

/** Step numbers are one-based and include the step that materializes the opaque result. */
data class TsDeferredFreshSite(
    val location: EtsStmtLocation,
    val capturedAtStep: ULong,
    val status: TsDeferredFreshStatus,
    val resumedAtStep: ULong? = null,
)

/** Includes every attempted snapshot and the live queues at the stopping boundary. */
data class TsDeferredFreshStatistics(
    val sites: List<TsDeferredFreshSite>,
    val primaryRemaining: Boolean,
    val alternativesRemaining: Boolean,
) {
    val snapshots: Int get() = sites.size
    val queued: Int get() = sites.count { it.status != TsDeferredFreshStatus.REJECTED }
    val resumed: Int get() = sites.count { it.resumedAtStep != null }
    val pending: Int get() = sites.count { it.status == TsDeferredFreshStatus.PENDING }
    val skipped: Int get() = sites.count { it.status == TsDeferredFreshStatus.SKIPPED }
}

internal data class TsDeferredFreshCall(val call: TsUnknownCall, val guard: UBoolExpr)

/**
 * Prefer the regular selector until exhaustion or the configured step threshold.
 * A separate queue for its descendants avoids reopening retired entry points in the fair selector.
 */
internal class TsDeferredFreshSelector(
    private val primary: UPathSelector<TsState>,
    private val limit: Int,
    private val priorityAfterSteps: ULong?,
    private val graph: TsGraph,
    coverage: CoverageStatistics<EtsMethod, EtsStmt, TsState>,
    private val externallyCovered: Set<EtsStmt>,
    private val currentStep: () -> ULong,
) : UPathSelector<TsState> {
    private data class Continuation(val state: TsState, val pending: TsDeferredFreshCall, val goals: List<EtsStmt>) {
        val location: EtsStmtLocation get() = pending.call.callSite.location
    }

    private val trackedMethods = coverage.coverageZone.toSet()
    private val uncovered = coverage.getUncoveredStatements().toMutableSet()
    private val attempts = linkedMapOf<EtsStmtLocation, TsDeferredFreshSite>()
    private val waiting = mutableListOf<Continuation>()
    private val alternatives = BfsPathSelector<TsState>()
    private var active = primary

    init {
        coverage.addOnCoveredObserver { _, _, statement -> uncovered.remove(statement) }
    }

    fun snapshot(state: TsState, call: TsUnknownCall): TsState? {
        val location = call.callSite.location
        val eligible = attempts.size < limit && location.method in trackedMethods &&
            !state.hasActiveUnknownCallModel && state.deferredFreshCallSite == null && !state.entryPointGuardActive
        if (!eligible || location in attempts) return null

        attempts[location] = TsDeferredFreshSite(location, currentStep(), TsDeferredFreshStatus.REJECTED)
        return state.clone()
    }

    fun defer(snapshot: TsState, call: TsUnknownCall, guard: UBoolExpr) {
        val successors = graph.successors(call.callSite).toList()
        val goals = bfsTraversal(successors, graph::successors).filter(::isUncovered).toList()
        if (goals.isEmpty()) {
            val location = call.callSite.location
            attempts[location] = attempts.getValue(location).copy(status = TsDeferredFreshStatus.SKIPPED)
            return
        }

        waiting += Continuation(snapshot, TsDeferredFreshCall(call, guard), goals)
    }

    fun guardFailed(call: TsUnknownCall) {
        val location = call.callSite.location
        attempts[location] = attempts.getValue(location).copy(status = TsDeferredFreshStatus.GUARD_FAILED)
    }

    private fun isUncovered(statement: EtsStmt): Boolean =
        statement in uncovered && statement !in externallyCovered

    private fun hasGoal(continuation: Continuation): Boolean = continuation.goals.any(::isUncovered)

    fun statistics(): TsDeferredFreshStatistics {
        val sites = attempts.toMutableMap()
        for (continuation in waiting) {
            val location = continuation.location
            val status = if (hasGoal(continuation)) TsDeferredFreshStatus.PENDING else TsDeferredFreshStatus.SKIPPED
            sites[location] = sites.getValue(location).copy(status = status)
        }
        return TsDeferredFreshStatistics(
            sites = sites.values.toList(),
            primaryRemaining = !primary.isEmpty(),
            alternativesRemaining = !alternatives.isEmpty(),
        )
    }

    // The final quantum observer may report external coverage. Close it before checking
    // the budget and deciding which (if any) alternative still has a goal.
    fun finishPrimaryIfExhausted(): Boolean {
        val fair = primary as? ConstantTimeFairPathSelector<*, *, *> ?: return false
        if (active !== primary || !primary.isEmpty()) return false

        fair.finishTimeQuantum()
        active = alternatives
        return isEmpty()
    }

    // UMachine also asks before checking the stop strategy and after stopping.
    override fun isEmpty(): Boolean = primary.isEmpty() && alternatives.isEmpty() && waiting.none(::hasGoal)

    override fun peek(): TsState {
        val priorityReached = priorityAfterSteps != null && currentStep() > priorityAfterSteps
        val canResume = alternatives.isEmpty() && (priorityReached || primary.isEmpty())
        if (canResume) {
            waiting.firstOrNull(::hasGoal)?.let(::resume)
        }

        active = if (alternatives.isEmpty()) primary else alternatives
        return active.peek()
    }

    private fun resume(next: Continuation) {
        waiting.remove(next)
        val location = next.location
        attempts[location] = attempts.getValue(location).copy(
            status = TsDeferredFreshStatus.RESUMED,
            resumedAtStep = currentStep(),
        )
        next.state.deferredFreshCallSite = next.pending.call.callSite
        next.state.pendingFreshCall = next.pending
        alternatives.add(listOf(next.state))
    }

    // Keep the same queue throughout a step, including add(forks) after remove(parent).
    override fun update(state: TsState) = active.update(state)

    override fun remove(state: TsState) = active.remove(state)

    override fun add(states: Collection<TsState>) = active.add(states)

    override fun drain(): Sequence<TsState> = sequence {
        // An unselected snapshot is a cached prefix, never an independent suspended input.
        waiting.clear()
        yieldAll(primary.drain())
        yieldAll(alternatives.drain())
    }
}
