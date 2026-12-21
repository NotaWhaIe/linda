package com.skycatslab.angelika

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class UsbHeartbeatTest {
    @Test fun ordinaryPulsesNeverAcknowledgeAProof() {
        val bytes = ByteArrayOutputStream()
        repeat(5) { UsbHeartbeat.send(bytes, false) }
        assertEquals("HHHHH", bytes.toString("US-ASCII"))
    }

    @Test fun oneProofIsOneFlushedWrite() {
        val bytes = object : ByteArrayOutputStream() {
            var writes = 0
            var flushes = 0
            override fun write(b: ByteArray, off: Int, len: Int) {
                writes++
                super.write(b, off, len)
            }
            override fun flush() { flushes++ }
        }
        UsbHeartbeat.send(bytes, true)
        assertEquals("HHK", bytes.toString("US-ASCII"))
        assertEquals(1, bytes.writes)
        assertEquals(1, bytes.flushes)
    }

    @Test fun timerCheckAndProofCheckCanEachTakeThirteenHundredMs() {
        // Model guardian.c: check STALE before reading the next byte. The timer
        // becomes due while consuming the first C (H on a connected UVC link).
        fun survives(packet: String): Boolean {
            var now = 0
            var last = 0
            var check = -2500
            for (event in packet + "H") {
                if (now - last >= 2400) return false
                if (event == 'H') last = now
                if (event == 'K' || now - check >= 2500) {
                    now += 1300
                    check = now
                }
            }
            return true
        }
        val bytes = ByteArrayOutputStream()
        UsbHeartbeat.send(bytes, true)
        assertFalse(survives("HK"))
        assertTrue(survives(bytes.toString("US-ASCII")))
    }
}
