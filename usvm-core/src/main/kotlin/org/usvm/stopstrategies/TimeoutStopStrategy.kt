package org.usvm.stopstrategies

import org.usvm.statistics.TimeStatistics
import kotlin.time.Duration
import kotlin.time.TimeMark

/** Absolute cutoff independent of when the machine started running. */
internal class DeadlineStopStrategy(private val deadline: TimeMark) : StopStrategy {
    override fun shouldStop(): Boolean = deadline.hasPassedNow()
}

/** Relative timeout measured from the machine start event. */
class TimeoutStopStrategy(private val timeout: Duration, private val timeStatistics: TimeStatistics<*, *>) : StopStrategy {
    override fun shouldStop(): Boolean =
        timeStatistics.runningTime > timeout
}
