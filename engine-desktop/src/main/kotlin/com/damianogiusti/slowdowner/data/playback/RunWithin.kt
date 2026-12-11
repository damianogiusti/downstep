package com.damianogiusti.slowdowner.data.playback

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration

/**
 * Runs [work] on a new daemon thread named [threadName] and waits for it at most [timeout]. True if
 * it ended in time; else it goes on alone, and a daemon thread never holds the process at exit.
 */
internal fun runWithin(timeout: Duration, threadName: String, work: () -> Unit): Boolean {
    val done = CountDownLatch(1)
    thread(isDaemon = true, name = threadName) {
        try {
            work()
        } finally {
            done.countDown()
        }
    }
    return done.await(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
}
