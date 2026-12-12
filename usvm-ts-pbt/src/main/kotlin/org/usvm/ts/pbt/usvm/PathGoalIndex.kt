package org.usvm.ts.pbt.usvm

import org.usvm.PathNode

/**
 * A path node identifies an immutable prefix. Keep matches independent of replay eligibility.
 * Only a native receipt can confirm coverage. Call [clear] whenever the site mapping grows.
 */
internal class PathGoalIndex<S : Any, G>(
    private val isBoundary: (S) -> Boolean,
    private val goalsAt: (S) -> Set<G>,
    private val requiredSuccessor: (G) -> S?,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val prefixes = linkedMapOf<PathNode<S>, Set<G>>()

    init {
        require(capacity > 0)
    }

    fun clear() = prefixes.clear()

    fun onPath(path: PathNode<S>): Set<G> {
        prefixes[path]?.let { return it }

        val suffix = hashSetOf<G>()
        var node = path
        var successor: S? = null
        while (true) {
            val parent = node.parent ?: break
            val site = node.statement
            if (isBoundary(site)) break

            // Even a cached prefix could not see which successor this fork took at its tip.
            for (goal in goalsAt(site)) {
                val required = requiredSuccessor(goal)
                if (required == null || required == successor) suffix += goal
            }

            val prefix = prefixes[node]
            if (prefix != null) {
                if (prefix.containsAll(suffix)) return remember(path, prefix)

                suffix += prefix
                break
            }

            successor = site
            node = parent
        }

        return remember(path, suffix)
    }

    private fun remember(path: PathNode<S>, matches: Set<G>): Set<G> {
        if (prefixes.size >= capacity) prefixes.remove(prefixes.keys.first())
        prefixes[path] = matches
        return matches
    }

    private companion object {
        const val DEFAULT_CAPACITY = 512
    }
}
