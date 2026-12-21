package com.skycatslab.angelika

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceTrackTest {
    private fun track(id: Int, uid: Int = 10213, type: String = "SPEECH", state: String = "Active") = """
          Client 1:
          - Port Id: 30 Session Id: $id UID: $uid
          - Format: 00000001 Sampling rate: 48000 Channels: 00000001
          - Attributes: { Content type: AUDIO_CONTENT_TYPE_$type Usage: AUDIO_USAGE_VOICE_COMMUNICATION Source: -1 Flags: 0x800 Tags:  }
          - Preferred Device Id: 00000000
          - State: $state
          - Stream: 0 flags: 00008000
          - Refcount: 1
    """

    private fun find(tracks: String) = VoiceTrack.find(
        "Outputs dump:\n AudioTrack Clients:\n$tracks\nInputs dump:\n${track(73)}", 10213)

    @Test fun onlyChatGptSpeechPlayback() {
        val actual = find(track(81) + track(89, type = "SONIFICATION") + track(97, state = "Inactive") +
            track(123, uid = 10208) + track(81))
        assertEquals(81, actual)
    }

    @Test fun neverAttachToMixMicrophoneMusicOrAmbiguousSession() {
        assertNull(find(""))
        assertNull(find(track(0)))
        assertNull(find(track(81) + track(97)))
        assertNull(find(track(81) + track(81, uid = 10208)))
        assertNull(find(track(81).replace("Stream: 0", "Stream: 3")))
        assertNull(find(track(81).replace("VOICE_COMMUNICATION", "MEDIA")))
        assertNull(VoiceTrack.find("Outputs dump:\n${track(81)}", 10213))
    }

    @Test fun extraStepsOnlyBeyondMaximum() {
        assertNull(VoiceTrack.step(0, up = true, atMax = false))
        assertNull(VoiceTrack.step(0, up = false, atMax = true))
        assertEquals(3, VoiceTrack.step(0, up = true, atMax = true))
        assertEquals(6, VoiceTrack.step(3, up = true, atMax = true))
        assertEquals(6, VoiceTrack.step(6, up = true, atMax = true))
        assertEquals(3, VoiceTrack.step(6, up = false, atMax = true))
        assertEquals(0, VoiceTrack.step(3, up = false, atMax = true))
    }
}
