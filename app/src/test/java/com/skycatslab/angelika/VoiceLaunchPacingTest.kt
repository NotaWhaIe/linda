package com.skycatslab.angelika

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLaunchPacingTest {
    @Test fun newStepRequiresMinimumDelay() {
        val pacing = VoiceLaunchPacing()
        assertTrue(pacing.allow("open_project", 0))
        assertFalse(pacing.allow("start_voice", 179))
        assertTrue(pacing.allow("start_voice", 180))
    }

    @Test fun repeatedActionStillHasCooldown() {
        val pacing = VoiceLaunchPacing()
        assertTrue(pacing.allow("start_voice", 100))
        assertFalse(pacing.allow("start_voice", 899))
        assertTrue(pacing.allow("start_voice", 900))
    }

    @Test fun incompletePageCannotTriggerEarlyNavigation() {
        val pacing = VoiceLaunchPacing()
        assertFalse(pacing.allow("leave_project", 0, complete = false))
        assertFalse(pacing.allow("open_explore", 50, complete = false))
        assertTrue(pacing.allow("open_project", 100))
        assertFalse(pacing.allow("back_from_project_chat", 300, complete = false))
        assertTrue(pacing.allow("back_from_project_chat", 900, complete = false))
    }

    @Test fun firstActionDoesNotWaitForUptime() {
        val pacing = VoiceLaunchPacing()
        assertTrue(pacing.allow("start_voice", 0))
    }
}
