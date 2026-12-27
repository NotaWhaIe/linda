package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class WakeInputTest {
    @Test fun speechBufferCoversColdStartWithoutChangingTheCallPreset() {
        val sampleBytesPerMs = WakeAudioCapture.SAMPLE_RATE * 2 / 1000
        assertEquals(2000, wakeBufferBytes(2048, true) / sampleBytesPerMs)
        assertEquals(8192, wakeBufferBytes(2048, false))
    }

    @Test fun bothSourcesRespectLargerDeviceMinimum() {
        for (speech in listOf(false, true)) {
            assertEquals(81920, wakeBufferBytes(40960, speech))
        }
    }

    @Test fun noSwitchForWiredAndNoDoubleOpenForSpeech() {
        for (speech in listOf(false, true)) {
            val calls = mutableListOf<Boolean>()
            val result = openWakeInput(speech, { fail("unexpected release") }) {
                calls += it
                it
            }
            assertEquals(speech, result)
            assertEquals(listOf(speech), calls)
        }
    }

    @Test fun unavailableSpeechInputIsClosedBeforeFallback() {
        val calls = mutableListOf<String>()
        val result = openWakeInput(true, { calls += "release" }) {
            calls += if (it) "recognition" else "communication"
            if (it) error("start failed")
            123
        }
        assertEquals(123, result)
        assertEquals(listOf("recognition", "release", "communication"), calls)
    }

    @Test(expected = SecurityException::class)
    fun permissionErrorIsNotRetried() {
        openWakeInput<Unit>(true, { fail("unexpected fallback") }) { throw SecurityException() }
    }
}
