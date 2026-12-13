package org.usvm.statistics.distances

import org.usvm.PathNode
import org.usvm.UCallStack
import org.usvm.statistics.ApplicationGraph
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.min

private typealias PathShortcuts<Statement> = WeakHashMap<PathNode<Statement>, WeakReference<PathNode<Statement>>>

/**
 * Calculates shortest distances from location (represented as statement and call stack) to the set of targets
 * considering only CFGs of methods on the call stack.
 *
 * Distances in graph remain the same, only the targets can change, so the local CFG distances are
 * cached while the targets of the method remain the same.
 *
 * @param targets initial collection of targets.
 * @param cfgStatistics [CfgStatistics] instance used to calculate local distances on each frame.
 */
class CallStackDistanceCalculator<Method, Statement>(
    targets: Collection<Statement>,
    private val cfgStatistics: CfgStatistics<Method, Statement>,
    private val applicationGraph: ApplicationGraph<Method, Statement>,
) : DistanceCalculator<Method, Statement, UInt> {

    // TODO: optimize for single target case
    private val targetsByMethod = hashMapOf<Method, HashSet<Statement>>()
    private val minLocalDistanceToTargetCache = hashMapOf<Method, HashMap<Statement, UInt>>()

    private var pathShortcuts: PathShortcuts<Statement>? = null

    init {
        for (target in targets) {
            val method = applicationGraph.methodOf(target)
            val statements = targetsByMethod.computeIfAbsent(method) { hashSetOf() }
            statements.add(target)
        }
    }

    private fun getMinDistanceToTargetInCurrentFrame(method: Method, statement: Statement): UInt {
        return minLocalDistanceToTargetCache.computeIfAbsent(method) { hashMapOf() }
            .computeIfAbsent(statement) {
                targetsByMethod[method]?.minOfOrNull { cfgStatistics.getShortestDistance(method, statement, it) } ?: UInt.MAX_VALUE
            }
    }

    fun addTarget(method: Method, statement: Statement): Boolean {
        val statements = targetsByMethod.computeIfAbsent(method) { hashSetOf() }
        val wasAdded = statements.add(statement)
        if (wasAdded) {
            // A new target can be inside a previously skipped path segment.
            pathShortcuts = null
            minLocalDistanceToTargetCache.remove(method)
        }
        return wasAdded
    }

    fun removeTarget(method: Method, statement: Statement): Boolean {
        val statements = targetsByMethod[method] ?: return false
        if (!statements.remove(statement)) return false

        if (statements.isEmpty()) {
            targetsByMethod.remove(method)
        }
        if (targetsByMethod.isEmpty()) {
            pathShortcuts = null
        }

        minLocalDistanceToTargetCache.remove(method)
        return true
    }

    /**
     * Checks the same active targets as forward distance, including external coverage updates.
     * Each shortcut skips only non-targets. Its destination is checked again after removals.
     */
    internal fun hasVisitedTarget(path: PathNode<Statement>): Boolean {
        if (targetsByMethod.isEmpty()) return false

        val shortcuts = pathShortcuts ?: PathShortcuts<Statement>().also {
            pathShortcuts = it
        }

        var candidate = path
        while (true) {
            val parent = candidate.parent ?: break
            val statement = candidate.statement
            val method = applicationGraph.methodOf(statement)
            val isTarget = targetsByMethod[method]?.contains(statement) == true
            if (isTarget) break

            candidate = shortcuts[candidate]?.get() ?: parent
        }

        // Compress the skipped segment for growing paths and forks. A live node retains
        // all its ancestors, so shortcuts need not keep any discarded path alive.
        val destination = WeakReference(candidate)
        var node = path
        while (node !== candidate) {
            node = shortcuts.put(node, destination)?.get() ?: checkNotNull(node.parent)
        }

        return candidate.parent != null
    }

    override fun calculateDistance(currentStatement: Statement, callStack: UCallStack<Method, Statement>): UInt {
        var currentMinDistanceToTarget = UInt.MAX_VALUE

        // minDistanceToTarget(F) =
        //  min(
        //      min distance from F to target in current frame (if there are any),
        //      min distance from F to return point R of current frame + minDistanceToTarget(point in prev frame where R returns)
        //  )
        for (i in callStack.indices) {
            val method = callStack[i].method
            val locationInMethod =
                if (i < callStack.size - 1) {
                    val returnSite = callStack[i + 1].returnSite
                    checkNotNull(returnSite) { "Not first call stack frame had null return site" }
                } else currentStatement

            val minDistanceToReturn = cfgStatistics.getShortestDistanceToExit(method, locationInMethod)
            val minDistanceToTargetInCurrentFrame = getMinDistanceToTargetInCurrentFrame(method, locationInMethod)

            val minDistanceToTargetInPreviousFrames =
                if (minDistanceToReturn == UInt.MAX_VALUE || currentMinDistanceToTarget == UInt.MAX_VALUE)
                    UInt.MAX_VALUE
                else
                    currentMinDistanceToTarget + minDistanceToReturn

            currentMinDistanceToTarget = min(minDistanceToTargetInPreviousFrames, minDistanceToTargetInCurrentFrame)
        }

        return currentMinDistanceToTarget
    }
}
