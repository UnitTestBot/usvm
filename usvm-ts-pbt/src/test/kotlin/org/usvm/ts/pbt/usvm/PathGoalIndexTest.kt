package org.usvm.ts.pbt.usvm

import org.junit.jupiter.api.Test
import org.usvm.PathNode
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PathGoalIndexTest {
    private data class Goal(val site: Int, val successor: Int? = null)

    private val goals = mutableSetOf(
        Goal(site = 1),
        Goal(site = 1, successor = 2),
        Goal(site = 1, successor = 3),
        Goal(site = 3, successor = 1),
        Goal(site = 4),
    )
    private var visits = 0

    private fun index(capacity: Int) = PathGoalIndex<Int, Goal>(
        isBoundary = { it == 0 },
        goalsAt = { site ->
            visits++
            goals.filterTo(hashSetOf()) { it.site == site }
        },
        requiredSuccessor = { it.successor },
        capacity = capacity,
    )

    @Test
    fun `a cached fork sees the chosen successor and never the sibling`() {
        val index = index(capacity = 4)
        val fork = PathNode.root<Int>() + 1

        val before = index.onPath(fork)
        val left = index.onPath(fork + 2)
        val right = index.onPath(fork + 3)
        val afterGuard = index.onPath(fork + 0 + 4)

        assertEquals(setOf(Goal(site = 1)), before)
        assertEquals(before + Goal(site = 1, successor = 2), left)
        assertEquals(before + Goal(site = 1, successor = 3), right)
        assertEquals(setOf(Goal(site = 4)), afterGuard)
    }

    @Test
    fun `a new native mapping also applies to earlier path segments`() {
        val index = index(capacity = 4)
        val path = PathNode.root<Int>() + 4 + 2
        val old = index.onPath(path)
        val newGoal = Goal(site = 4, successor = 2)

        goals += newGoal
        index.clear()
        val updated = index.onPath(path + 3)

        assertEquals(setOf(Goal(site = 4)), old)
        assertEquals(old + newGoal, updated)
    }

    @Test
    fun `arbitrary forks and evictions agree with a full reverse traversal`() {
        val random = Random(seed = 757)
        val index = index(capacity = 7)
        val paths = mutableListOf(PathNode.root<Int>())

        repeat(2_000) {
            val parent = if (random.nextBoolean()) paths.last() else paths.random(random)
            var path = parent
            repeat(random.nextInt(from = 1, until = 6)) { path += random.nextInt(until = 6) }
            paths += path

            val actual = index.onPath(path)

            assertEquals(fullTraversal(path), actual)
        }
    }

    private fun fullTraversal(path: PathNode<Int>): Set<Goal> {
        val matches = hashSetOf<Goal>()
        var successor: Int? = null
        for (site in path.allStatements) {
            if (site == 0) break

            goals.filterTo(matches) { it.site == site && (it.successor == null || it.successor == successor) }
            successor = site
        }
        return matches
    }

    @Test
    fun `consecutive queries inspect at most the new node and its parent`() {
        val index = index(capacity = 8)
        var path = PathNode.root<Int>()
        val length = 10_000

        repeat(length) {
            path += 1
            index.onPath(path)
            index.onPath(path)
        }

        assertEquals(2 * length - 1, visits)
        assertEquals(setOf(Goal(site = 1)), index.onPath(path))
        assertTrue(index.onPath(PathNode.root()).isEmpty())
    }
}
