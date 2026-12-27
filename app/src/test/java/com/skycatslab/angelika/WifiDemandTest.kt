package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class WifiDemandTest {
    @Test fun audioAndVideoAreIndependent() {
        val d = WifiDemand()
        d.update(1, 0)
        val first = d.mic(0)
        assertTrue(first > 0)
        assertFalse(d.video(0))
        d.update(3, 100)
        assertTrue(d.video(100))
        assertEquals(first, d.mic(100))
        d.update(2, 200)
        assertEquals(0, d.mic(200))
        assertTrue(d.video(200))
        d.update(1, 300)
        assertNotEquals(first, d.mic(300))
    }
    @Test fun phoneStopRequiresReleaseAndNewRequest() {
        val d = WifiDemand()
        d.update(3, 100)
        d.stop(1)
        d.update(3, 200)
        assertTrue(d.video(200))
        assertEquals(0, d.mic(200))
        d.stop(2)
        d.update(3, 400)
        assertFalse(d.video(400))
        d.update(0, 500)
        d.update(3, 600)
        assertTrue(d.video(600))
        assertTrue(d.mic(600) > 0)
    }
    @Test fun missedHeartbeatRevokesBoth() {
        val d = WifiDemand()
        d.update(3, 100)
        val mic = d.mic(100)
        assertFalse(d.video(951))
        assertEquals(0, d.mic(951))
        d.update(3, 952)
        assertNotEquals(mic, d.mic(952))
    }
    @Test(expected = IllegalArgumentException::class)
    fun refuseUnknownCommand() { WifiDemand().update(4, 0) }
}
