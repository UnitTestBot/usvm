package org.usvm.samples.controlflow

import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.usvm.PathSelectionStrategy
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.test.util.checkers.between
import org.usvm.test.util.checkers.eq
import org.usvm.test.util.checkers.ge
import org.usvm.test.util.checkers.ignoreNumberOfAnalysisResults
import org.usvm.util.Options
import org.usvm.util.UsvmTest
import org.usvm.util.isException


internal class CyclesTest : JavaMethodTestRunner() {
    @Test
    fun testForCycle() = withOptions(options.copy(loopIterativeDeepening = true)) {
        checkDiscoveredProperties(
            Cycles::forCycle,
            eq(3),
            { _, x, _ -> x <= 0 },
            { _, x, _ -> x in 1..6 },
            { _, x, _ -> x >= 7 },
            invariants = arrayOf({ _, x, r -> r == if (x >= 7) 1 else -1 }),
        )
    }

    @Test
    fun testForCycleFour() = withOptions(options.copy(loopIterativeDeepening = true)) {
        checkDiscoveredProperties(
            Cycles::forCycleFour,
            eq(3),
            { _, x, _ -> x <= 0 },
            { _, x, _ -> x in 1..5 },
            { _, x, _ -> x >= 6 },
            invariants = arrayOf({ _, x, r -> r == if (x >= 6) 1 else -1 }),
        )
    }

    // Let each loop exit finish before NURS explores the next iteration of the same body.
    @Test
    fun testForCycleJayHorn() = withOptions(options.copy(loopIterativeDeepening = true)) {
        checkDiscoveredProperties(
            Cycles::forCycleFromJayHorn,
            eq(2),
            { _, x, r -> x <= 0 && r == 0 },
            { _, x, r -> x > 0 && r == 2 * x }
        )
    }

    @UsvmTest(
        [Options([PathSelectionStrategy.RANDOM_PATH])]
    )
    fun testFiniteCycle(options: UMachineOptions) {
        withOptions(options) {
            checkDiscoveredProperties(
                Cycles::finiteCycle,
                ignoreNumberOfAnalysisResults,
                { _, _, r -> r != null && r % 519 == 0 },
            )
        }
    }

    @Test
    fun testWhileCycle() = withOptions(options.copy(loopIterativeDeepening = true)) {
        checkDiscoveredProperties(
            Cycles::whileCycle,
            eq(2),
            { _, x, r -> x <= 0 && r == 0 },
            { _, x, r -> x > 0 && r == (0 until x).sum() }
        )
    }

    @Test
    fun testCallInnerWhile() {
        checkDiscoveredProperties(
            Cycles::callInnerWhile,
            between(1..2),
            { _, x, r -> x >= 42 && r == Cycles().callInnerWhile(x) }
        )
    }

    @Test
    fun testInnerLoop(): Unit = withOptions(
        options.copy(
            // collect all states without coverage limit
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            loopIterationLimit = 10,
            stopOnCoverage = -1
        ),
    ){
        withOptions(
            options.copy(
                stopOnCoverage = 0,
                stateCollectionStrategy = StateCollectionStrategy.ALL,
                collectedStatesLimit = 100,
            )
        ) {
            checkDiscoveredProperties(
                Cycles::innerLoop,
                ignoreNumberOfAnalysisResults,
                { _, x, r -> x in 1..3 && r == 0 },
                { _, x, r -> x == 4 && r == 1 },
                { _, x, r -> x >= 5 && r == 0 }
            )
        }
    }

    @Test
    fun testDivideByZeroCheckWithCycles() {
        checkDiscoveredPropertiesWithExceptions(
            Cycles::divideByZeroCheckWithCycles,
            ge(3),
            { _, n, _, r -> n < 5 && r.isException<IllegalArgumentException>() },
            { _, n, x, r -> n >= 5 && x == 0 && r.isException<ArithmeticException>() },
            { _, n, x, r -> n >= 5 && x != 0 && r.getOrNull() == Cycles().divideByZeroCheckWithCycles(n, x) }
        )
    }

    @Test
    @Disabled("Pass, but slows down the process a lot")
    fun moveToExceptionTest() {
        checkDiscoveredPropertiesWithExceptions(
            Cycles::moveToException,
            /*eq(3)*/ignoreNumberOfAnalysisResults, // TODO minimization
            { _, x, r -> x < 400 && r.isException<IllegalArgumentException>() },
            { _, x, r -> x > 400 && r.isException<IllegalArgumentException>() },
            { _, x, r -> x == 400 && r.isException<IllegalArgumentException>() },
        )
    }
}
