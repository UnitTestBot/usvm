package org.usvm.samples.controlflow

import org.junit.jupiter.api.Test
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.test.util.checkers.between
import org.usvm.test.util.checkers.ignoreNumberOfAnalysisResults


internal class CycleDependedConditionTest : JavaMethodTestRunner() {
    @Test
    fun testCycleDependedOneCondition() {
        checkDiscoveredProperties(
            CycleDependedCondition::oneCondition,
            // The early return can cover the loop body before a shorter loop finishes.
            between(2..3),
            { _, x, _ -> x <= 0 },
            { _, x, _ -> x > 2 },
            invariants = arrayOf({ _, x, r -> r == if (x > 2) 1 else 0 }),
        )
    }

    @Test
    fun testCycleDependedTwoCondition() {
        checkDiscoveredProperties(
            CycleDependedCondition::twoCondition,
            between(2..4),
            { _, x, _ -> x <= 0 },
            { _, x, _ -> x == 4 },
            invariants = arrayOf({ _, x, r -> r == if (x == 4) 1 else 0 }),
        )
    }


    @Test
    fun testCycleDependedThreeCondition() {
        checkDiscoveredProperties(
            CycleDependedCondition::threeCondition,
            ignoreNumberOfAnalysisResults,
            { _, x, _ -> x <= 0 },
            { _, x, _ -> x in 1..5 || x == 7 },
            { _, _, r -> r == 1 },
            invariants = arrayOf({ _, x, r -> r == if (x >= 6 && x != 7) 1 else 0 }),
        )
    }


    @Test
    fun testCycleDependedOneConditionHigherNumber() {
        checkDiscoveredProperties(
            CycleDependedCondition::oneConditionHigherNumber,
            between(2..3),
            { _, x, _ -> x <= 0 },
            { _, x, _ -> x > 100 },
            invariants = arrayOf({ _, x, r -> r == if (x > 100) 1 else 0 }),
        )
    }
}
