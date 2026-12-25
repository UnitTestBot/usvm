package org.usvm.ts.pbt.usvm

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.utils.callExpr
import org.usvm.UPathSelector
import org.usvm.machine.TsEntryPointGuardResultStmt
import org.usvm.machine.TsGraph
import org.usvm.machine.TsMethodCall
import org.usvm.machine.state.TsState

/** Opt into landmark scheduling with -Dusvm.pbt.selector=HINT. MIX retains the alternating policy. */
internal enum class CoverageSelector {
    HINT,
    MIX,
    ;

    companion object {
        fun configured(value: String? = System.getProperty("usvm.pbt.selector")): CoverageSelector = when (value) {
            null, "MIX" -> MIX
            "HINT" -> HINT
            else -> error("Expected -Dusvm.pbt.selector=HINT or MIX, got '$value'")
        }
    }

    fun usesHints(evidence: UsvmCoverageEvidenceStatus): Boolean =
        this == HINT && (evidence == UsvmCoverageEvidenceStatus.EXACT || evidence == UsvmCoverageEvidenceStatus.PARTIAL)
}

/** Initial hits guide scheduling only. Retiring one never confirms or charges a coverage goal. */
internal class CoverageHints<G>(initialHits: Set<G>) {
    private val landmarks = initialHits.toMutableSet()

    fun active(available: Set<G>): Set<G> = if (landmarks.isEmpty()) available else available + landmarks

    fun completed(crossed: (Set<G>) -> Set<G>) {
        if (landmarks.isEmpty()) return
        val visited = crossed(landmarks)
        landmarks.removeAll(visited)
    }
}

internal data class HintChoice<S, G>(val state: S, val goal: G? = null, val distance: Int? = null)

/** Prefer the most crossings, then the closest site. Missing distances fall back to DFS, never pruning. */
internal class HintPathSelector<S : Any, G : Any, P : Any>(
    initial: Collection<S>,
    private val active: () -> Set<G>,
    private val point: (S) -> P,
    private val crossed: (S, Set<G>) -> Set<G>,
    private val distances: (G) -> Map<P, Int>,
    private val prioritize: ((Collection<S>, S) -> S)? = null,
    private val record: (size: Int, head: S, choice: HintChoice<S, G>) -> Unit,
) : UPathSelector<S> {
    private val states = LinkedHashSet(initial)

    // Keep the BFS comparison queue separate from stable insertion order used to break ties.
    private val baseline = LinkedHashSet(initial)

    override fun isEmpty(): Boolean = states.isEmpty()

    override fun add(states: Collection<S>) {
        this.states.addAll(states)
        baseline.addAll(states)
    }

    override fun update(state: S) = Unit

    override fun remove(state: S) {
        states.remove(state)
        baseline.remove(state)
    }

    override fun drain(): Sequence<S> = sequence {
        while (states.isNotEmpty()) {
            val state = states.first()
            remove(state)
            yield(state)
        }
    }

    override fun peek(): S {
        val ordinary = if (states.size == 1) HintChoice<S, G>(states.first()) else choose(active())
        val priority = if (states.size > 1) prioritize?.invoke(states, ordinary.state) else null
        val choice = if (priority == null || priority === ordinary.state) ordinary else HintChoice<S, G>(priority)
        record(states.size, baseline.first(), choice)
        baseline.remove(choice.state)
        baseline.add(choice.state)
        return choice.state
    }

    private fun choose(goals: Set<G>): HintChoice<S, G> {
        if (goals.isEmpty()) return HintChoice(states.last())

        // Index every method before reading distances. A new caller can introduce return links.
        val points = states.associateWith(point)
        var best: HintChoice<S, G>? = null
        var count = 0
        for (state in states) {
            val visited = crossed(state, goals)
            if (visited.size > count) {
                best = HintChoice(state, visited.first(), distance = 0)
                count = visited.size
            }
        }
        if (best != null) return best

        var minimum = Int.MAX_VALUE
        for (goal in goals) {
            val reverse = distances(goal)
            for ((state, site) in points) {
                val distance = reverse[site] ?: continue
                if (distance < minimum) {
                    best = HintChoice(state, goal, distance)
                    minimum = distance
                }
            }
        }
        return best ?: HintChoice(states.last())
    }
}

/** Context-insensitive calls and returns are ranking hints only. */
internal class HintDistances<G>(
    private val graph: TsGraph,
    private val sites: (G) -> Set<EtsStmt>,
    private val statementLimit: Int,
) {
    private val predecessors = hashMapOf<EtsStmt, MutableSet<EtsStmt>>()
    private val indexed = hashSetOf<EtsMethod>()
    private val distances = hashMapOf<G, Map<EtsStmt, Int>>()

    fun point(state: TsState): EtsStmt {
        val here = state.currentStatement
        val site = when (here) {
            is TsEntryPointGuardResultStmt -> here.entryPoint
            is TsMethodCall -> here.returnSite
            else -> here
        }
        register(site.location.method)
        return site
    }

    private fun link(from: EtsStmt, to: EtsStmt) {
        predecessors.getOrPut(to) { linkedSetOf() }.add(from)
    }

    private fun register(start: EtsMethod) {
        if (start in indexed || indexed.size >= METHOD_LIMIT) return
        distances.clear()
        val work = ArrayDeque<EtsMethod>()
        work.add(start)
        while (work.isNotEmpty() && indexed.size < METHOD_LIMIT) {
            val method = work.removeFirst()
            if (!indexed.add(method)) continue

            for (stmt in graph.statementsOf(method)) {
                val next = graph.successors(stmt).toList()
                next.forEach { link(stmt, it) }
                if (stmt.callExpr != null) registerCallees(stmt, next, work)
            }
        }
    }

    private fun registerCallees(stmt: EtsStmt, next: List<EtsStmt>, work: ArrayDeque<EtsMethod>) {
        for (callee in graph.callees(stmt)) {
            graph.entryPoints(callee).forEach { link(stmt, it) }
            for (exit in graph.exitPoints(callee)) {
                next.forEach { link(exit, it) }
            }
            if (callee !in indexed) work.add(callee)
        }
    }

    fun reverse(goal: G): Map<EtsStmt, Int> = distances.getOrPut(goal) {
        val result = hashMapOf<EtsStmt, Int>()
        val todo = ArrayDeque<EtsStmt>()
        for (site in sites(goal)) {
            result[site] = 1
            todo.add(site)
        }

        while (todo.isNotEmpty() && result.size < statementLimit) {
            val stmt = todo.removeFirst()
            val next = result.getValue(stmt) + 1
            for (prev in predecessors[stmt].orEmpty()) {
                if (result.putIfAbsent(prev, next) == null) todo.add(prev)
            }
        }
        result
    }

    private companion object {
        const val METHOD_LIMIT = 256
    }
}
