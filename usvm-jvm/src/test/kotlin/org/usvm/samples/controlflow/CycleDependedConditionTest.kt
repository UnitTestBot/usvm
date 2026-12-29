package org.usvm.samples.controlflow

import org.junit.jupiter.api.Test
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.test.util.checkers.between
import org.usvm.test.util.checkers.eq
import org.usvm.test.util.checkers.ignoreNumberOfAnalysisResults


internal class CycleDependedConditionTest : JavaMethodTestRunner() {
    @Test
    fun testCycleDependedOneCondition() = withOptions(options.copy(loopIterativeDeepening = true)) {
        checkDiscoveredProperties(
            CycleDependedCondition::oneCondition,
            eq(3),
            { _, x, _ -> x <= 0 },
            { _, x, _ -> x in 1..2 },
            { _, x, _ -> x > 2 },
            invariants = arrayOf({ _, x, r -> r == if (x > 2) 1 else 0 }),
        )
    }

    @Test
    fun testCycleDependedTwoCondition() = withOptions(options.copy(loopIterativeDeepening = true)) {
        checkDiscoveredProperties(
            CycleDependedCondition::twoCondition,
            between(3..4),
            { _, x, _ -> x <= 0 },
            { _, x, _ -> x in 1..3 },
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
    fun testCycleDependedOneConditionHigherNumber() = withOptions(options.copy(loopIterativeDeepening = true)) {
        checkDiscoveredProperties(
            CycleDependedCondition::oneConditionHigherNumber,
            eq(3),
            { _, x, _ -> x <= 0 },
            { _, x, _ -> x in 1..100 },
            { _, x, _ -> x > 100 },
            invariants = arrayOf({ _, x, r -> r == if (x > 100) 1 else 0 }),
        )
    }
}
