package org.usvm.test

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.usvm.util.RealTimeStopwatch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class RealTimeStopwatchTests {
    private val timeSource = TestTimeSource()
    private val stopwatch = RealTimeStopwatch(timeSource)

    @Test
    fun `reads elapsed time while running and ignores repeated start`() {
        stopwatch.start()
        timeSource += 400.milliseconds
        stopwatch.start()
        timeSource += 200.milliseconds

        assertEquals(600.milliseconds, stopwatch.elapsed)
    }

    @Test
    fun `accumulates only running periods`() {
        stopwatch.start()
        timeSource += 400.milliseconds
        stopwatch.stop()
        timeSource += 500.milliseconds
        stopwatch.stop()
        stopwatch.start()
        timeSource += 100.milliseconds
        stopwatch.stop()

        assertEquals(500.milliseconds, stopwatch.elapsed)
    }

    @Test
    fun `reset discards elapsed time and stops a running watch`() {
        stopwatch.start()
        timeSource += 100.milliseconds

        stopwatch.reset()
        timeSource += 100.milliseconds

        assertEquals(Duration.ZERO, stopwatch.elapsed)
        assertFalse(stopwatch.isRunning)
    }
}
