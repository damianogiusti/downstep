package com.damianogiusti.slowdowner.desktop

import com.damianogiusti.slowdowner.data.playback.EngineCloseResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class QuitStepsTest {

    private val time = TestTimeSource()
    private val steps = QuitSteps(time)

    @Test
    fun `before the first step nothing is current or slowest`() {
        assertEquals("", steps.current)
        assertEquals("", steps.slowest())
    }

    @Test
    fun `when a finished step took longest then it is the slowest`() {
        steps.enter("save")
        time += 4.seconds
        steps.enter("ui")
        time += 1.seconds
        steps.enter("engine")
        time += 2.seconds
        assertEquals("engine", steps.current)
        assertEquals("save", steps.slowest())
    }

    @Test
    fun `when the step in progress took longest then it is the slowest`() {
        steps.enter("save")
        time += 1.seconds
        steps.enter("engine")
        time += 3.seconds
        assertEquals("engine", steps.slowest())
    }

    @Test
    fun `only an engine left behind gives a reason to log`() {
        assertNull(engineLeftWaiting(EngineCloseResult.FREED))
        assertEquals("calls", engineLeftWaiting(EngineCloseResult.CALLS_STILL_RUNNING))
        assertEquals("free", engineLeftWaiting(EngineCloseResult.FREE_STILL_RUNNING))
    }
}
