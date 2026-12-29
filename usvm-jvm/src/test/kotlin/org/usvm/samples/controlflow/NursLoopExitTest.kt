package org.usvm.samples.controlflow

import org.junit.jupiter.api.Test
import org.usvm.PathSelectionStrategy
import org.usvm.SolverType
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.test.util.checkers.eq

internal class NursLoopExitTest : JavaMethodTestRunner() {
    @Test
    fun `NURS finishes positive inputs after the zero iteration path covers the return`() {
        val search = options.copy(
            pathSelectionStrategies = listOf(PathSelectionStrategy.CLOSEST_TO_UNCOVERED_RANDOM),
            solverType = SolverType.YICES,
            randomSeed = 0,
            stepLimit = 128uL,
        )

        withOptions(search) {
            for (loop in listOf(Cycles::forCycleFromJayHorn, Cycles::whileCycle)) {
                checkDiscoveredProperties(
                    loop,
                    eq(2),
                    { _, x, result -> x <= 0 && result == 0 },
                    { _, x, result -> x > 0 && result == loop(Cycles(), x) },
                )
            }
        }
    }
}
