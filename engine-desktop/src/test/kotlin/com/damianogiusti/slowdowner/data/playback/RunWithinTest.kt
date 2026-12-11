package com.damianogiusti.slowdowner.data.playback

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class RunWithinTest {

    @Test
    fun `when the work ends in time then it reports so`() {
        assertTrue(runWithin(5.seconds, "test-work") {})
    }

    @Test
    fun `when the work outlasts the timeout then the caller goes on and the work still ends`() {
        // A stand-in for a native free stuck on the output device: the quit must not wait for it.
        val release = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val started = TimeSource.Monotonic.markNow()
        val isDone = runWithin(100.milliseconds, "test-work") {
            release.await()
            ended.countDown()
        }
        val waited = started.elapsedNow()
        assertFalse(isDone)
        assertTrue(waited < 2.seconds, "waited $waited")
        release.countDown()
        assertTrue(ended.await(5, TimeUnit.SECONDS))
    }
}
