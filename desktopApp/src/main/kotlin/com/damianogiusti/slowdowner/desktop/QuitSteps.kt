package com.damianogiusti.slowdowner.desktop

import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The steps of a quit, timed: the watchdog names the one it is stuck in, a slow quit the one that took
 * longest. Names come from a small fixed set: they become a property in Sentry.
 */
internal class QuitSteps(private val timeSource: TimeSource = TimeSource.Monotonic) {

    /** Read by the watchdog's thread. Empty before the first step. */
    @Volatile
    var current: String = ""
        private set
    private var currentStart: TimeMark = timeSource.markNow()
    private val finished = mutableMapOf<String, Duration>()

    /** Ends the current step and starts [step]. The steps run on more than one thread, one at a time. */
    @Synchronized
    fun enter(step: String) {
        if (current.isNotEmpty()) finished[current] = currentStart.elapsedNow()
        current = step
        currentStart = timeSource.markNow()
    }

    /** The longest step so far, the one in progress included. Empty before the first step. */
    @Synchronized
    fun slowest(): String {
        val all = if (current.isEmpty()) finished else finished + (current to currentStart.elapsedNow())
        return all.maxByOrNull { it.value }?.key.orEmpty()
    }
}
