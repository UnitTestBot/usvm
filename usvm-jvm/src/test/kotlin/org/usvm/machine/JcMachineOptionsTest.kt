package org.usvm.machine

import org.junit.jupiter.api.Test
import org.usvm.PathSelectionStrategy
import org.usvm.SolverType
import org.usvm.UMachineOptions
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.samples.primitives.IntExamples
import org.usvm.util.getJcMethodByName
import kotlin.test.assertEquals
import kotlin.test.assertSame

class JcMachineOptionsTest : JavaMethodTestRunner() {
    @Test
    fun `JVM and sample tests default to coverage-guided NURS and Yices`() {
        val method = cp.getJcMethodByName(IntExamples::max).method

        JcMachine(cp).use { machine ->
            val states = machine.analyze(method)

            assertEquals(expected = 2, actual = states.size)
            assertEquals(expected = SolverType.YICES, actual = machine.options.solverType)
            assertEquals(
                expected = listOf(PathSelectionStrategy.CLOSEST_TO_UNCOVERED_RANDOM),
                actual = machine.options.pathSelectionStrategies,
            )
            assertEquals(expected = machine.options.solverType, actual = options.solverType)
            assertEquals(expected = machine.options.pathSelectionStrategies, actual = options.pathSelectionStrategies)
        }
    }

    @Test
    fun `explicit BFS and Z3 remain available`() {
        val method = cp.getJcMethodByName(IntExamples::max).method
        val explicitOptions = UMachineOptions(
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            solverType = SolverType.Z3,
        )

        JcMachine(cp, explicitOptions).use { machine ->
            val states = machine.analyze(method)

            assertSame(expected = explicitOptions, actual = machine.options)
            assertEquals(expected = 2, actual = states.size)
        }
    }
}
