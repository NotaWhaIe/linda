package com.skycatslab.angelika

import org.junit.Test
import org.junit.Assert.*
import com.skycatslab.angelika.WebcamControl.Action.*

class WebcamControlTest {
    private val state = WebcamControl()
    private val use = "1000 0123456789abcdef"

    @Test fun idleAndEnumerationDoNotStart() {
        for (line in listOf(null, "1000 -", "1000 bad", "0 0123456789abcdef", "1000 - xyz"))
            assertEquals(NONE, state.poll(line, 1000, false))
    }

    @Test fun manualSurvivesPcIdle() {
        state.begin(true)
        assertEquals(NONE, state.poll(null, 1000, true))
        assertEquals(NONE, state.poll(use, 1000, true))
        assertEquals(NONE, state.poll("1001 -", 1001, true))
    }

    @Test fun computerStopAndTimeout() {
        assertEquals(START, state.poll(use, 1000, false))
        state.begin(false)
        assertEquals(NONE, state.poll(use, 1001, true))
        assertEquals(STOP, state.poll(use, 1005, true))
        assertEquals(STOP, state.poll("1002 -", 1002, true))
    }

    @Test fun stopOnPhoneBlocksCurrentCallOnly() {
        state.poll(use, 1000, false)
        state.begin(false)
        state.stop()
        assertEquals(NONE, state.poll(use, 1001, false))
        assertEquals(START, state.poll("1001 fedcba9876543210", 1001, false))
    }

    @Test fun stopInGapStillBlocksReplay() {
        state.poll(use, 1000, false)
        state.begin(false)
        assertEquals(STOP, state.poll(null, 1001, true))
        state.stop(1001)
        assertEquals(NONE, state.poll(use, 1002, false))
        assertEquals(START, state.poll("1002 fedcba9876543210", 1002, false))
    }

    @Test fun pairedPauseNeedsFreshDemand() {
        assertEquals(START, state.poll(use, 1000, false))
        state.begin(false)
        state.stop(1001, temporary = true)
        assertEquals(NONE, state.poll(null, 1002, false))
        assertEquals(NONE, state.poll(use, 1010, false))
        assertEquals(START, state.poll("1010 0123456789abcdef", 1010, false))
    }

    @Test fun pairedGapMayRecoverWithSameId() {
        state.poll(use, 1000, false)
        state.begin(false)
        assertEquals(STOP, state.poll(null, 1001, true))
        state.stop(1001, temporary = true)
        assertEquals(START, state.poll(use, 1002, false))
    }

    @Test fun explicitStopWhileSuspendedStillRejectsCurrentStream() {
        state.poll(use, 1000, false)
        state.begin(false)
        state.stop(1001, temporary = true)
        state.stop(1002)
        state.stop(1003, temporary = true)
        assertEquals(NONE, state.poll(use, 1003, false))
        assertEquals(START, state.poll("1003 fedcba9876543210", 1003, false))
    }

    @Test fun stopInBackgroundRejectsReplacementInsteadOfOldPreview() {
        state.poll(use, 1000, false)
        state.begin(false)
        state.stop(1001, temporary = true)
        val replacement = "fedcba9876543210"
        state.stop(1003, requestedSession = replacement)
        assertEquals(NONE, state.poll("1004 $replacement", 1004, false))
        assertEquals(START, state.poll("1005 0123456789abcdee", 1005, false))
    }

    @Test fun pauseAloneDoesNotRejectReplacement() {
        state.poll(use, 1000, false)
        state.begin(false)
        val replacement = "fedcba9876543210"
        state.stop(1001, temporary = true, requestedSession = replacement)
        assertEquals(START, state.poll("1002 $replacement", 1002, false))
    }

    @Test fun manualPauseDoesNotResumeAutomatically() {
        state.begin(true)
        state.poll(use, 1000, true)
        state.stop(1001, temporary = true)
        assertFalse(state.manual)
        assertEquals(NONE, state.poll(use, 1002, false))
    }

    @Test fun manualWaitAndStopBeforeFirstDemand() {
        state.begin(true)
        assertEquals(NONE, state.poll(null, 1000, false))
        assertTrue(state.manual)
        state.stop(1000)
        assertFalse(state.manual)
        assertEquals(NONE, state.poll(use, 1001, false))
        assertEquals(NONE, state.poll("1010 0123456789abcdef", 1010, false))
    }
}
