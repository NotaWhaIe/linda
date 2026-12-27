package com.skycatslab.angelika

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import org.junit.Assert.*
import org.junit.Test

class WifiTlsTest {
    @Test fun heartbeatAndBinaryFrames() {
        val data = byteArrayOf(0,0, 0,3, 0,-1,8, 0,1,7)
        val input = DataInputStream(data.inputStream())
        val sink = ByteArrayOutputStream()
        WifiTls.receive(input, sink) { input.available() > 0 }
        assertArrayEquals(byteArrayOf(0,-1,8,7), sink.toByteArray())
    }

    @Test(expected = IllegalArgumentException::class)
    fun refuseOversize() {
        WifiTls.receive(DataInputStream(byteArrayOf(-1,-1).inputStream()), ByteArrayOutputStream()) { true }
    }

    @Test(expected = java.io.EOFException::class)
    fun dropTruncated() {
        WifiTls.receive(DataInputStream(byteArrayOf(0,2,12).inputStream()), ByteArrayOutputStream()) { true }
    }

    @Test fun wifiDoesNotPassAsUsbSample() {
        val sample = "1798189000 20 31 40 52 47 3 98 1798792753 1 1798190000 18 65 334 0123456789abcdef"
        assertFalse(DeskPipe.validSample("W3 $sample"))
        assertTrue(DeskPipe.validSample(sample))
        assertNull(DeskLink.parse(sample, 1798189026))
    }
}
