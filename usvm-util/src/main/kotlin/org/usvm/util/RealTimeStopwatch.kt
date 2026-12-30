package org.usvm.util

import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Measures elapsed time independently of changes to the system clock.
 */
class RealTimeStopwatch(private val timeSource: TimeSource = TimeSource.Monotonic) : Stopwatch {
    private var startedAt: TimeMark? = null
    private var accumulated = Duration.ZERO

    override val elapsed: Duration
        get() = accumulated + (startedAt?.elapsedNow() ?: Duration.ZERO)

    override val isRunning: Boolean
        get() = startedAt != null

    override fun start() {
        if (startedAt == null) startedAt = timeSource.markNow()
    }

    override fun stop() {
        val start = startedAt ?: return
        accumulated += start.elapsedNow()
        startedAt = null
    }

    override fun reset() {
        startedAt = null
        accumulated = Duration.ZERO
    }
}
