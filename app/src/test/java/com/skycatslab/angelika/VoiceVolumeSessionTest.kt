package com.skycatslab.angelika

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceVolumeSessionTest {
    private val scale = SpeakerScale(15, 1, 11)

    @Test fun ownWakeRecognizerAllowsKeysButUnrelatedCallsDoNot() {
        assertTrue(idleAudioMode(android.media.AudioManager.MODE_NORMAL, false, false))
        assertTrue(idleAudioMode(android.media.AudioManager.MODE_IN_COMMUNICATION, true, true))
        assertFalse(idleAudioMode(android.media.AudioManager.MODE_IN_COMMUNICATION, false, true))
        assertFalse(idleAudioMode(android.media.AudioManager.MODE_IN_COMMUNICATION, true, false))
        assertFalse(idleAudioMode(android.media.AudioManager.MODE_IN_CALL, true, true))
        assertFalse(idleAudioMode(android.media.AudioManager.MODE_RINGTONE, true, true))
    }

    @Test fun delayedSpeakerStartsWithConfirmedGainOnlyOnce() {
        for (db in listOf(0, 3, 6)) {
            val call = VoiceVolumeSession()
            assertNull(call.takeStartupGainDb(0, false, false, db))
            assertEquals(db, call.takeStartupGainDb(1000, true, false, db))
            assertNull(call.takeStartupGainDb(2000, true, false, db))
        }
    }

    @Test fun clockShowsBothVolumesAndSeparatesGain() {
        assertEquals("Звук 50% (Джарвис 50%)", speakerLabel(50, 0))
        assertEquals("Звук 30% (Джарвис 30%)", speakerLabel(30, 6))
        assertEquals("Звук 100% (Джарвис +3 дБ)", speakerLabel(100, 3))
        assertEquals("Звук 100% (Джарвис +6 дБ)", speakerLabel(100, 6))
        assertEquals("Звук 100% (Джарвис 100%)", speakerLabel(100, 9))
    }

    @Test fun secondCallRestoresOnlyConfirmedManualGainAtFullVolume() {
        var saved = 0
        for (db in listOf(3, 6)) {
            val requested = VoiceTrack.step(saved, up = true, atMax = true)
            assertEquals(db, requested)
            assertEquals(saved, retainedGain(saved, true)) // outstanding search
            saved = retainedGain(saved, true, confirmed = requested)
            assertEquals(db, VoiceVolumeSession().takeStartupGainDb(0, true, false, saved))
        }
        assertEquals(6, VoiceTrack.step(saved, up = true, atMax = true))
        assertEquals(0, retainedGain(saved, true, confirmed = 0))
        assertEquals(0, retainedGain(99, true))
    }

    @Test fun lowerThenRaiseDoesNotRearmBoost() {
        val low = scale.step(scale.fromMedia(15), -1, true)
        val saved = retainedGain(6, scale.atMax(low))
        assertEquals(0, saved)
        val high = scale.step(low, 1, true)
        assertTrue(scale.atMax(high))
        assertEquals(0, VoiceVolumeSession().takeStartupGainDb(0, true, false, saved))
        assertEquals(0, retainedGain(6, false, confirmed = 3))
    }

    @Test fun manualKeyCancelsPendingIncrease() {
        val start = VoiceVolumeSession()
        assertNull(start.takeStartupGainDb(400, false, true, 6))
        assertNull(start.takeStartupGainDb(900, true, false, 6))
        assertNull(VoiceVolumeSession().takeStartupGainDb(0, true, true, 6))
    }

    @Test fun headsetDisconnectDoesNotReapplyGain() {
        val call = VoiceVolumeSession()
        assertNull(call.takeStartupGainDb(0, false, false, 6))
        assertNull(call.takeStartupGainDb(6000, true, false, 6))
        val active = VoiceVolumeSession()
        assertEquals(3, active.takeStartupGainDb(200, true, false, 3))
        active.rebind()
        assertEquals(3, active.takeStartupGainDb(15000, true, false, 3))
        assertNull(active.takeStartupGainDb(16000, false, false, 3))
        assertNull(active.takeStartupGainDb(17000, true, false, 3))
    }

    @Test fun initialHeadsetCancelsGainEvenOnQuickDisconnect() {
        val call = VoiceVolumeSession()
        call.externalOutput()
        assertNull(call.takeStartupGainDb(2000, true, false, 6))
        assertNull(call.takeStartupGainDb(3000, true, false, 6))
    }

    @Test fun releaseLossOfFocusAndRepeatLimitStopHeldKey() {
        val key = VolumeHold()
        key.start(1, 11)
        assertEquals(1, key.repeatStep())
        assertFalse(key.release(-1))
        assertTrue(key.release(1))
        assertNull(key.repeatStep())
        key.start(-1, 11)
        repeat(11) { assertEquals(-1, key.repeatStep()) }
        assertNull(key.repeatStep())
        key.start(1, 11)
        key.cancel()
        assertNull(key.repeatStep())
    }

    @Test fun callWithoutKeysKeepsExactPhoneIndex() {
        for (i in 0..15) {
            val start = scale.reconcile(null, SpeakerLevels(i, 11))
            assertEquals(i, start.media)
            assertEquals(start, scale.reconcile(start, start))
            assertEquals(start, scale.reconcile(null, start))
        }
    }

    @Test fun heldKeysMoveVoiceOnEveryStepUntilHardwareLimit() {
        for (i in 0..15) for (direction in listOf(-1, 1)) {
            var current = scale.fromMedia(i)
            repeat(20) {
                val next = scale.step(current, direction, true)
                assertEquals((current.voice + direction).coerceIn(1, 11), next.voice)
                assertEquals(next, scale.fromMedia(next.media))
                assertTrue((next.media - current.media) * direction >= 0)
                assertEquals(next, scale.reconcile(next, next))
                current = next
            }
            assertEquals(if (direction > 0) 15 else 0, current.media)
        }
    }

    @Test fun idleKeysMoveMediaOneIndexEvenOnFlatVoiceSteps() {
        for (i in 0..15) for (dir in listOf(-1, 1)) {
            assertEquals(scale.fromMedia((i + dir).coerceIn(0, 15)),
                scale.step(scale.fromMedia(i), dir, false))
        }
    }

    @Test fun externalSliderUsesOnlyChangedSourceAndNeverRoundsBack() {
        val level = scale.fromMedia(6)
        assertEquals(SpeakerLevels(6, 4), level)
        assertEquals(scale.fromMedia(5), scale.reconcile(level, SpeakerLevels(5, 4)))
        assertEquals(scale.fromMedia(15), scale.reconcile(level, SpeakerLevels(6, 11)))
        assertEquals(scale.fromMedia(8), scale.reconcile(level, SpeakerLevels(8, 11)))
        assertEquals(SpeakerLevels(0, 1), scale.reconcile(null, SpeakerLevels(0, 11)))
    }

    @Test fun profilesRespectRestartAndUnrelatedSettings() {
        assertFalse(AssistantDeviceLevels.shouldApplyVolume(null, true, false))
        assertFalse(AssistantDeviceLevels.shouldApplyVolume(true, true, false))
        assertTrue(AssistantDeviceLevels.shouldApplyVolume(false, true, false))
        assertTrue(AssistantDeviceLevels.shouldApplyVolume(false, false, true))
    }

    @Test fun relativeVoiceCommandActuallyMovesPhoneOneStep() {
        for (i in 0..15) for (up in listOf(true, false)) {
            val percent = AssistantDeviceLevels.relativeVolume(i, 15, up)
            assertEquals((i + if (up) 1 else -1).coerceIn(0, 15), volumeIndex(percent, 100, 0, 15))
        }
    }
}
