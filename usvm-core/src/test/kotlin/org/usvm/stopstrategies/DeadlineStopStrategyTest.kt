package org.usvm.stopstrategies

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.usvm.TestMethod
import org.usvm.TestState
import org.usvm.UMachineOptions
import org.usvm.statistics.TimeStatistics
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class DeadlineStopStrategyTest {
    @Test
    fun `time spent before creating the strategy counts against the absolute deadline`() {
        val clock = TestTimeSource()
        val options = UMachineOptions(
            timeout = Duration.INFINITE,
            stopOnCoverage = 0,
            deadline = clock.markNow() + 5.seconds,
        )
        clock += 4.seconds
        val strategy = createStopStrategy(options, targets = emptyList())

        assertFalse(strategy.shouldStop())
        clock += 1.seconds
        assertTrue(strategy.shouldStop())
    }

    @Test
    fun `a deadline can stop a machine before its relative timeout`() {
        val clock = TestTimeSource()
        val options = UMachineOptions(stopOnCoverage = 0, timeout = 20.seconds, deadline = clock.markNow() + 1.seconds)
        val statistics = TimeStatistics<TestMethod, TestState>()
        val strategy = createStopStrategy(options, targets = emptyList(), timeStatisticsFactory = { statistics })

        clock += 1.seconds

        assertTrue(strategy.shouldStop())
    }

    @Test
    fun `a future deadline does not disable the relative timeout`() {
        val clock = TestTimeSource()
        val options = UMachineOptions(stopOnCoverage = 0, timeout = 1.seconds, deadline = clock.markNow() + 5.seconds)
        val statistics = mockk<TimeStatistics<TestMethod, TestState>>()
        every { statistics.runningTime } returns 2.seconds

        val strategy = createStopStrategy(options, targets = emptyList(), timeStatisticsFactory = { statistics })

        assertTrue(strategy.shouldStop())
    }
}
