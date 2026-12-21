package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class UsbVoiceTransferTest {
    private val key = 7L to 12
    private val t = UsbVoiceTransfer(key, 123L, 44)

    @Test fun neverClickAfterRequestOrWindowChange() {
        assertFalse(t.claimClick(null, 123, 44, true))
        assertFalse(t.claimClick(8L to 12, 123, 44, true))
        assertFalse(t.claimClick(7L to 13, 123, 44, true))
        assertFalse(t.claimClick(key, 124, 44, true))
        assertFalse(t.claimClick(key, 123, 45, true))
        assertFalse(t.claimClick(key, 123, 44, false))
        assertTrue(t.claimClick(key, 123, 44, true))
        assertFalse(t.claimClick(key, 123, 44, true))
    }

    @Test fun ambiguousTreeAndBusyOrUnknownInputNeverGrantAudio() {
        assertFalse(t.finished(true, false, true, false, false, false, true))
        assertTrue(t.claimClick(key, 123, 44, true))
        for (mask in 0..63) {
            fun flag(bit: Int) = mask and (1 shl bit) != 0
            for (recording in listOf(null, false, true)) {
                val accepted = t.finished(flag(0), flag(1), flag(2), flag(3), flag(4), recording, flag(5))
                val eligible = mask in setOf(37, 53, 61) && recording == false
                assertEquals("mask=$mask recording=$recording", eligible, accepted)
            }
        }
    }

    @Test fun focusAndResumeInEitherOrderMayDispatchOnlyOnce() {
        for (focusFirst in listOf(false, true)) {
            val transfer = UsbVoiceTransfer(key, 123, 44)
            assertFalse(transfer.claimReturn(true, true))
            assertTrue(transfer.claimClick(key, 123, 44, true))
            assertFalse(transfer.claimReturn(false, true))
            var focus = focusFirst
            var resumed = !focusFirst
            assertFalse(transfer.claimReturn(true, focus && resumed))
            focus = true
            resumed = true
            assertTrue(transfer.claimReturn(true, focus && resumed))
            assertFalse(transfer.claimReturn(true, true))
        }
    }

    @Test fun neverAttenuateMixChangedOrStalePlayback() {
        assertFalse(matchingVoiceTrack(null, null, 0))
        assertFalse(matchingVoiceTrack(0, 0, 0))
        assertFalse(matchingVoiceTrack(5, 6, 12))
        assertFalse(matchingVoiceTrack(5, null, 12))
        assertFalse(matchingVoiceTrack(5, 5, -1))
        assertFalse(matchingVoiceTrack(5, 5, 401))
        assertTrue(matchingVoiceTrack(5, 5, 400))
    }

    @Test fun timeoutAndRebindRequireManualCheckAndSuccessfulRelease() {
        for (clicked in listOf(false, true)) {
            val transfer = UsbVoiceTransfer(key, 123, 44)
            if (clicked) assertTrue(transfer.claimClick(key, 123, 44, true))
            fun done(audio: Boolean?, released: Boolean) =
                transfer.finished(true, false, true, true, true, audio, released)
            repeat(2) {
                transfer.requireManualCheck()
                assertFalse(transfer.claimClick(key, 123, 44, true))
                assertFalse(done(false, true))
                assertFalse(transfer.claimReturn(true, true))
                assertFalse(transfer.beginManualCheck(124, 44))
                assertFalse(transfer.beginManualCheck(123, 45))
                assertTrue(transfer.beginManualCheck(123, 44))
                assertFalse(transfer.beginManualCheck(123, 44))
                assertFalse(done(false, false))
                assertFalse(done(null, true))
                assertFalse(done(true, true))
                assertTrue(done(false, true))
            }
            assertTrue(transfer.claimReturn(true, true))
        }
    }
}
