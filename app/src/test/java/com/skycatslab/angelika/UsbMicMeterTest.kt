package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class UsbMicMeterTest {
    private val meter = UsbMicMeter()
    private val on = UsbDemand.parse("1 42 1 1 1")
    private var now = 1000L

    private fun send(sample: Int, count: Int = 8): Int? {
        val pcm = ByteArray(960) { if (it % 2 == 0) sample.toByte() else (sample shr 8).toByte() }
        val original = pcm.copyOf()
        repeat(count) { now += 10; meter.sent(pcm, 3, 42, now) }
        assertArrayEquals(original, pcm)
        return meter.read(3, on, now)
    }

    @Test fun signedPcmAndSilence() {
        assertEquals(UsbMicMeter.SILENCE, send(0))
        assertEquals(-90, send(-1))
        assertEquals(-30, send(1024))
        assertEquals(-6, send(-16384))
        assertEquals(0, send(32767))
        assertEquals(0, send(-32768))
    }

    @Test fun sparseSignalIsNotDigitalSilence() {
        val pcm = ByteArray(960)
        pcm[0] = 20
        meter.sent(pcm, 3, 42, now)
        assertEquals(-100, send(0, 7))
        assertNotEquals(-100, UsbMicMeter.SILENCE)
    }

    @Test fun averagesEnergyAndOnlyPublishesFullWindows() {
        assertNull(send(0, 4))
        assertNull(send(-32768, 3))
        assertEquals(-3, send(32767, 1))
        assertEquals(-3, send(0, 7))
        assertEquals(UsbMicMeter.SILENCE, send(0, 1))
    }

    @Test fun noReadingOnPauseDisconnectOrStaleSamples() {
        assertEquals(-30, send(1024))
        assertNull(meter.read(4, on, now))
        assertNull(meter.read(3, on.copy(id = 43), now))
        assertNull(meter.read(3, UsbDemand.OFF, now))
        assertNull(meter.read(3, UsbDemand.parse("1 42 0 1 0"), now))
        assertNull(meter.read(3, UsbDemand.parse("1 42 1 1 0"), now))
        assertNull(meter.read(3, on, now + 251))
        meter.reset()
        assertNull(meter.read(3, on, now))
    }

    @Test fun oldSamplesDoNotLeakAcrossGapsOrReset() {
        send(32767, 7)
        now += 300
        assertNull(send(0, 1))
        assertEquals(UsbMicMeter.SILENCE, send(0, 7))
        send(32767, 7)
        meter.reset()
        assertNull(send(0, 1))
        assertEquals(UsbMicMeter.SILENCE, send(0, 7))
    }

    @Test fun logarithmicSpeechScale() {
        assertEquals(0f, UsbMicMeter.fraction(-100), 0f)
        assertEquals(0.5f, UsbMicMeter.fraction(-36), 0f)
        assertEquals(1f, UsbMicMeter.fraction(0), 0f)
        for (db in -72..-1) assertTrue(UsbMicMeter.fraction(db) < UsbMicMeter.fraction(db + 1))
    }
}
