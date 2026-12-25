package org.usvm.ts.pbt.usvm

import kotlinx.serialization.Serializable
import org.jacodb.ets.model.EtsIfStmt
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStmt
import org.usvm.PathNode
import org.usvm.machine.TsEntryPointGuardResultStmt
import org.usvm.machine.state.TsState

/** Signed ids describe truthy (+) and falsy (-) outcomes in one verified source file. */
@Serializable
data class DecisionSite(val id: Int, val kind: String, val start: Int, val end: Int) {
    val shortCircuit: Boolean get() = kind == "&&" || kind == "||"
}

/** Outcomes and adjacent pairs from one source and its ordered, fully admitted examples. */
@Serializable
data class DecisionHistory(
    val sha256: String,
    val inputHash: String,
    val count: Int,
    val mode: String,
    val sites: List<DecisionSite>,
    val hits: Set<Int>,
    val pairs: List<List<Int>>,
) {
    init {
        require(mode in setOf("simple", "full", "single", "cascade", "observe"))
        require(count > 0 && sites.isNotEmpty())
        require(sites.map { it.id } == (1..sites.size).toList())
        require(sites.all { it.start >= 0 && it.start < it.end })
        require(hits.all { it != 0 && it in -sites.size..sites.size })
        require(pairs.all { it.size == 2 && hits.containsAll(it) })
    }
}

/** Cached ends of immutable path prefixes. An unobserved transition is a priority, never a constraint. */
internal class DecisionPrefixes<S : Any>(
    private val decision: (S, S) -> Int?,
    private val boundary: (S) -> Boolean,
    private val baseline: Set<Pair<Int, Int>>,
    private val singles: Boolean,
    private val capacity: Int = 4096,
) {
    private data class Prefix(val previous: Int?, val fresh: Set<Pair<Int, Int>>)

    private val cache = linkedMapOf<PathNode<S>, Prefix>()
    private val completed = hashSetOf<Pair<Int, Int>>()
    private val empty = Prefix(previous = null, fresh = emptySet())

    init {
        require(capacity > 0)
    }

    fun score(path: PathNode<S>): Int = prefix(path).fresh.count { it !in completed }

    fun complete(path: PathNode<S>) {
        completed.addAll(prefix(path).fresh)
    }

    private fun prefix(path: PathNode<S>): Prefix {
        cache[path]?.let { return it }

        var cursor = path
        val stack = ArrayList<PathNode<S>>()
        while (cursor.parent != null && cursor !in cache) {
            stack.add(cursor)
            cursor = requireNotNull(cursor.parent)
        }

        var tip = cache[cursor] ?: empty
        for (node in stack.asReversed()) {
            val parent = requireNotNull(node.parent)
            if (parent.parent != null) {
                val site = parent.statement
                val reset = boundary(site)
                val event = decision(site, node.statement)
                if (reset) {
                    tip = empty
                } else if (event != null) {
                    tip = append(tip, event)
                }
            }
            if (cache.size >= capacity) cache.remove(cache.keys.first())
            cache[node] = tip
        }
        return tip
    }

    private fun append(prefix: Prefix, event: Int): Prefix {
        val prior = if (singles) 0 else prefix.previous
        if (prior == null) return Prefix(event, prefix.fresh)

        val key = prior to event
        val known = key in baseline || key in prefix.fresh || key in completed
        return Prefix(event, if (known) prefix.fresh else prefix.fresh + key)
    }
}

/** Record a decision only after the successor has actually been chosen. */
internal class DecisionRanking private constructor(
    private val mode: String,
    private val branches: Map<EtsStmt, Fork>,
    private val prefixes: DecisionPrefixes<EtsStmt>,
    private val primary: DecisionPrefixes<EtsStmt>?,
) {
    private class Fork(val id: Int, val yes: EtsStmt, val no: EtsStmt) {
        fun outcome(next: EtsStmt) = when (next) {
            yes -> id
            no -> -id
            else -> null
        }
    }

    private var compared = 0
    private var preferred = 0
    private var rerouted = 0
    private var maximum = 0
    private var primaryTurns = 0
    private var pairOverrides = 0

    fun prefer(states: Collection<TsState>, fallback: TsState): TsState {
        compared++
        if (mode == "observe") return fallback

        val usePrimary = primary != null && states.any { primary.score(it.pathNode) > 0 }
        val ranking = if (usePrimary) requireNotNull(primary) else prefixes
        if (usePrimary) primaryTurns++

        var best = fallback
        var high = ranking.score(fallback.pathNode)
        for (state in states) {
            if (state === fallback) continue
            val score = ranking.score(state.pathNode)
            if (score > high) {
                best = state
                high = score
            }
        }
        if (high > 0) preferred++
        if (best !== fallback) rerouted++
        if (best !== fallback && !usePrimary && mode != "single") pairOverrides++
        maximum = maxOf(maximum, high)
        return best
    }

    fun complete(state: TsState) {
        primary?.complete(state.pathNode)
        prefixes.complete(state.pathNode)
    }

    fun summary() = "Decision ranking: mode=$mode sites=${branches.size} comparisons=$compared " +
        "positive=$preferred rerouted=$rerouted maximum=$maximum primary=$primaryTurns pairOverrides=$pairOverrides"

    companion object {
        fun create(scene: EtsScene, evidence: DecisionHistory): DecisionRanking? {
            val file = scene.projectFiles.singleOrNull() ?: return null
            val statements = file.allClasses.flatMap { it.methods }.flatMap { it.cfg.stmts }
            val bySpan = statements.filterIsInstance<EtsIfStmt>().mapNotNull { stmt ->
                val origin = stmt.location.origin ?: return@mapNotNull null
                (origin.startOffset to origin.endOffset) to stmt
            }.groupBy({ it.first }, { it.second })
            val branches = mutableMapOf<EtsStmt, Fork>()
            for ((span, sites) in evidence.sites.groupBy { it.start to it.end }) {
                val matches = bySpan[span] ?: return null
                if (matches.size != sites.size) return null

                // In if (a && b) both forks have the binary expression's range.
                // The first fork dominates the final test in the frontend's DFS order.
                val shared = sites.size > 1
                val valid = sites.size == 2 && sites.count { it.shortCircuit } == 1 &&
                    matches.map { it.location.method }.distinct().size == 1
                if (shared && !valid) return null

                val ordered = matches.sortedBy { it.location.index }
                val descriptors = sites.sortedByDescending { it.shortCircuit }
                for ((stmt, site) in ordered.zip(descriptors)) {
                    if (evidence.mode == "simple" && site.shortCircuit) continue
                    val graph = stmt.location.method.cfg
                    val successors = graph.successors(stmt).toList()
                    if (successors.size != 2 || successors[0] == successors[1]) return null
                    branches[stmt] = Fork(site.id, yes = successors[0], no = successors[1])
                }
            }
            if (branches.isEmpty()) return null

            val singles = evidence.mode == "single"
            val existing = if (singles) {
                evidence.hits.mapTo(hashSetOf()) { 0 to it }
            } else {
                evidence.pairs.mapTo(hashSetOf()) { it.first() to it.last() }
            }
            val prefixes = DecisionPrefixes<EtsStmt>(
                decision = { current, next -> branches[current]?.outcome(next) },
                boundary = { it is TsEntryPointGuardResultStmt },
                baseline = existing,
                singles = singles,
            )
            val primary = if (evidence.mode == "cascade") {
                val observedOutcomes = evidence.hits.mapTo(hashSetOf()) { 0 to it }
                DecisionPrefixes<EtsStmt>(
                    decision = { current, next -> branches[current]?.outcome(next) },
                    boundary = { it is TsEntryPointGuardResultStmt },
                    baseline = observedOutcomes,
                    singles = true,
                )
            } else {
                null
            }
            return DecisionRanking(evidence.mode, branches, prefixes, primary)
        }
    }
}
