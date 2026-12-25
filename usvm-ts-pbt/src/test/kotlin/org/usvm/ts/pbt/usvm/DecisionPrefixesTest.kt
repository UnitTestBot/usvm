package org.usvm.ts.pbt.usvm

import org.junit.jupiter.api.Test
import org.usvm.PathNode
import kotlin.test.assertEquals

class DecisionPrefixesTest {
    private fun ranking(single: Boolean = false) = DecisionPrefixes<Int>(
        decision = { from, to ->
            when (from) {
                1 -> if (to == 2) 1 else -1
                4 -> if (to == 5) 2 else -2
                else -> null
            }
        },
        boundary = { it == 0 },
        baseline = if (single) setOf(0 to 1, 0 to 2, 0 to -1, 0 to -2) else setOf(1 to -2, -1 to 2),
        singles = single,
        capacity = 3,
    )

    @Test
    fun newPairOfOldOutcomesSurvivesEvictionAndForks() {
        val pairs = ranking()
        val outcomes = ranking(single = true)
        val fork = PathNode.root<Int>() + 1 + 2 + 3 + 4

        assertEquals(0, pairs.score(fork))
        assertEquals(0, outcomes.score(fork + 5))
        assertEquals(1, pairs.score(fork + 5))
        assertEquals(0, pairs.score(fork + 6))
        assertEquals(1, pairs.score(fork + 5 + 7 + 8 + 9 + 10))
        assertEquals(0, pairs.score(fork + 0 + 4 + 5))
    }

    @Test
    fun completionRetiresOnlyObservedPairs() {
        val pairs = ranking()
        val prefix = PathNode.root<Int>() + 1 + 2 + 4 + 5

        pairs.complete(prefix)

        assertEquals(0, pairs.score(prefix))
        assertEquals(1, pairs.score(prefix + 1 + 2 + 4 + 5))
        assertEquals(1, pairs.score(PathNode.root<Int>() + 1 + 3 + 4 + 6))
    }
}
