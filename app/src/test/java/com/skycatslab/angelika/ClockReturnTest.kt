package com.skycatslab.angelika

import org.junit.Assert.assertEquals
import org.junit.Test

class ClockReturnTest {
    @Test fun confirmedReturnEndsPollingBeforeManualReopen() {
        assertEquals(ClockReturn.RESTORE, clockReturnAction("com.browsec.vpn", "linda", 0))
        assertEquals(ClockReturn.STOP, clockReturnAction("linda", "linda", 1, requested = true))
    }

    @Test fun delayedWindowAndFailedFirstReturn() {
        val screens = listOf("linda", null, "com.browsec.vpn", "com.browsec.vpn", "linda")
        assertEquals(listOf(ClockReturn.WAIT, ClockReturn.WAIT, ClockReturn.RESTORE,
            ClockReturn.RESTORE, ClockReturn.STOP),
            screens.mapIndexed { index, pkg -> clockReturnAction(pkg, "linda", index) })
    }

    @Test fun userSwitchAndTimeoutStopRecovery() {
        assertEquals(ClockReturn.STOP, clockReturnAction("another.app", "linda", 1))
        assertEquals(ClockReturn.STOP, clockReturnAction(null, "linda", 6))
        assertEquals(ClockReturn.STOP, clockReturnAction("com.browsec.vpn", "linda", 6))
    }
}
