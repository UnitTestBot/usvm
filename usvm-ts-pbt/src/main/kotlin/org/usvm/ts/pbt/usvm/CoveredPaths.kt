package org.usvm.ts.pbt.usvm

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsBooleanConstant
import org.jacodb.ets.model.EtsIfStmt
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsReturnStmt
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.model.EtsType
import org.usvm.UExpr
import org.usvm.UMockEvaluator
import org.usvm.UMockSymbol
import org.usvm.UPathSelector
import org.usvm.USort
import org.usvm.isTrue
import org.usvm.machine.state.TsState
import org.usvm.model.UModelBase
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.contains

/**
 * Change only the interpretation of input symbols. In particular, a sample of 1 must not
 * add x == 1 to the path constraints, since the violating input on this path may be 0.
 */
internal fun coveredPathModels(
    initial: TsState,
    projection: UsvmDeclaredDomainProjection,
    inputs: List<PropertyInput>,
    hints: UsvmInputHints,
): List<UModelBase<EtsType>> {
    val base = initial.models.singleOrNull() ?: return emptyList()
    val symbols = projection.inputs.mapNotNull { it.value as? UMockSymbol<*> }
    if (symbols.size != inputs.size || symbols.isEmpty()) return emptyList()

    val ctx = initial.ctx
    return hints.tuples.asSequence().distinct().mapNotNull { tuple ->
        if (tuple.size != inputs.size) return@mapNotNull null

        val values = mutableMapOf<UMockSymbol<*>, UExpr<out USort>>()
        for ((i, sample) in tuple.withIndex()) {
            if (sample !in inputs[i].domain) return@mapNotNull null
            val value = when (sample) {
                is JsConcreteValue.Boolean -> ctx.mkBool(sample.value)
                is JsConcreteValue.Number -> ctx.mkFp(sample.toDouble(), ctx.fp64Sort)
                else -> return@mapNotNull null
            }
            if (symbols[i].sort != value.sort) return@mapNotNull null
            values[symbols[i]] = value
        }

        val evaluator = object : UMockEvaluator {
            override fun <S : USort> eval(symbol: UMockSymbol<S>): UExpr<S> {
                val value = values[symbol] ?: return base.mocker.eval(symbol)
                return value.asExpr(symbol.sort)
            }
        }
        val model = UModelBase(
            ctx = ctx,
            stack = base.stack,
            types = base.types,
            mocker = evaluator,
            regions = base.regions,
            nullRef = base.nullRef,
        )

        val constraints = initial.pathConstraints.softConstraintsSourceSequence
        model.takeIf { constraints.all { constraint -> model.eval(constraint).isTrue } }
    }.toList()
}

/**
 * The ordinary selector keeps its original, unrestricted root. The second root carries a set
 * of concrete models through their common prefix. A split partitions the set, so one arm with
 * many representatives still needs only one symbolic execution. Give each search alternate
 * turns, even when every source edge already has a hit.
 */
internal class CoveredPathSelector(
    private val ordinary: UPathSelector<TsState>,
    initial: TsState,
    models: List<UModelBase<EtsType>>,
    private val pathLimit: Int,
    private val crossed: (TsState) -> Set<UsvmCoverageEdge>,
) : UPathSelector<TsState> {
    private val routes = linkedSetOf<TsState>()
    private var selected: TsState? = null
    private val startedInputs = models.size
    private var routeTurn = true
    private var incomplete = false
    private var checked = 0
    private val represented = linkedSetOf<UsvmCoverageEdge>()
    private var confirmed = false
    private var released = false
    private var confirmedAfterRelease = false

    var onRoute = false
        private set

    init {
        require(models.isNotEmpty())

        val shared = initial.clone()
        shared.models = models
        shared.followModels = true
        routes.add(shared)
    }

    private val hasRoute get() = routes.isNotEmpty() && (checked < pathLimit || routes.any { !it.followModels })

    override fun isEmpty(): Boolean = !hasRoute && ordinary.isEmpty()

    override fun peek(): TsState {
        onRoute = hasRoute && (routeTurn || ordinary.isEmpty())
        routeTurn = !onRoute
        if (!onRoute) return ordinary.peek()

        // Priorities change at splits and finishes. Reuse the choice on straight-line code.
        val state = selected ?: nextRoute()
        selected = state

        // A predicate like "if (bad) return false" must be allowed to take its failing
        // edge. Replaying its successful guard would make the negated result inconsistent.
        if (state.followModels && isPredicateDecision(state)) {
            // Only the prefix spends a slot. All its predicate continuations share it.
            recordPath(state)
            state.followModels = false
        }
        released = !state.followModels
        return state
    }

    private fun nextRoute(): TsState {
        if (routes.size == 1) return routes.first()

        // Finish the predicate even if its prefix consumed the last slot.
        val continuation = routes.firstOrNull { !it.followModels }
        if (continuation != null) return continuation

        // Prefer a new representative over another combination of already checked edges.
        return routes.firstOrNull { state -> crossed(state).any { it !in represented } } ?: routes.first()
    }

    private fun isPredicateDecision(state: TsState): Boolean {
        val site = state.currentStatement as? EtsIfStmt ?: return false
        if (state.entryPointGuardActive || site.location.method != state.entrypoint) return false

        return state.entrypoint.cfg.successors(site).any(::returnsFalse)
    }

    private fun returnsFalse(site: EtsStmt): Boolean {
        if (site is EtsReturnStmt) {
            val value = site.returnValue as? EtsBooleanConstant
            return value?.value == false
        }

        // The TS frontend also emits `tmp := false` followed by `return tmp`.
        val assignment = site as? EtsAssignStmt ?: return false
        val value = assignment.rhv as? EtsBooleanConstant ?: return false
        val local = assignment.lhv as? EtsLocal ?: return false
        val next = site.location.method.cfg.successors(site)
            .singleOrNull() as? EtsReturnStmt
        return !value.value && next?.returnValue == local
    }

    override fun add(states: Collection<TsState>) {
        if (onRoute) {
            routes.addAll(states)
            selected = null
        } else {
            ordinary.add(states)
        }
    }

    override fun update(state: TsState) {
        if (state !in routes) ordinary.update(state)
    }

    override fun remove(state: TsState) {
        if (routes.remove(state)) {
            selected = null
            incomplete = incomplete || state.modelReplayIncomplete
        } else {
            ordinary.remove(state)
        }
    }

    override fun drain(): Sequence<TsState> = sequence {
        while (routes.isNotEmpty()) {
            val next = routes.first()
            remove(next)
            yield(next)
        }
        yieldAll(ordinary.drain())
    }

    fun checkPath(state: TsState): Boolean {
        if (!state.followModels) return true
        if (checked >= pathLimit) return false

        recordPath(state)
        return true
    }

    private fun recordPath(state: TsState) {
        checked++
        represented.addAll(crossed(state))
        selected = null
    }

    fun accepted() {
        confirmed = onRoute && !released
        confirmedAfterRelease = onRoute && released
    }

    fun snapshot(rejectedCandidates: Int) = UsvmCoveredPathStatistics(
        startedInputs = startedInputs,
        checkedPaths = checked,
        representedEdges = represented,
        incompleteReplay = incomplete || routes.any { it.modelReplayIncomplete },
        rejectedCandidates = rejectedCandidates,
        confirmedOnRoute = confirmed,
        confirmedAfterRelease = confirmedAfterRelease,
    )
}
