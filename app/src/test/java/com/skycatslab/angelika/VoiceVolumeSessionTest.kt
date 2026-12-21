package com.skycatslab.angelika

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceVolumeSessionTest {
    @Test fun delayedSpeakerIsMaximizedOnlyOnce() {
        val start = VoiceVolumeSession()
        assertNull(start.takeStartupGainDb(0, speaker = false, manual = false))
        assertEquals(6, start.takeStartupGainDb(1000, speaker = true, manual = false))
        assertNull(start.takeStartupGainDb(2000, speaker = true, manual = false))
    }

    @Test fun onlyANewCallRestoresSixAfterManualReduction() {
        val call = VoiceVolumeSession()
        val db = requireNotNull(call.takeStartupGainDb(0, speaker = true, manual = false))
        assertEquals(6, db)
        assertEquals(3, VoiceTrack.step(db, up = false, atMax = true))
        assertNull(call.takeStartupGainDb(300, speaker = true, manual = true))
        assertNull(call.takeStartupGainDb(1000, speaker = true, manual = false))
        assertEquals(6, VoiceVolumeSession().takeStartupGainDb(0, speaker = true, manual = false))
    }

    @Test fun manualKeyCancelsPendingIncrease() {
        val start = VoiceVolumeSession()
        assertNull(start.takeStartupGainDb(400, speaker = false, manual = true))
        assertNull(start.takeStartupGainDb(900, speaker = true, manual = false))
        assertNull(VoiceVolumeSession().takeStartupGainDb(0, speaker = true, manual = true))
    }

    @Test fun lateHeadsetDisconnectDoesNotRaiseVolume() {
        val start = VoiceVolumeSession()
        assertNull(start.takeStartupGainDb(0, speaker = false, manual = false))
        assertNull(start.takeStartupGainDb(6000, speaker = true, manual = false))
    }

    @Test fun endRestoresQuieterLevelWithoutUndoingManualReduction() {
        val session = VoiceVolumeSession()
        assertNull(session.restoreLevel(11))
        session.rememberSpeaker(3)
        assertEquals(3, session.restoreLevel(11))
        assertNull(session.restoreLevel(2))
    }

    @Test fun profileSwitchDuringSpeakerCallTakesEffectAtEnd() {
        val session = VoiceVolumeSession()
        assertFalse(session.deferProfile(3))
        session.rememberSpeaker(8)
        assertTrue(session.deferProfile(2))
        assertEquals(2, session.restoreLevel(11))
    }
}
