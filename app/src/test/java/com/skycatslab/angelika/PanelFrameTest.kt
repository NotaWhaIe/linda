package com.skycatslab.angelika

import java.io.DataInputStream
import java.io.EOFException
import org.junit.Assert.*
import org.junit.Test

class PanelFrameTest {
    private fun read(length: Int, marker: String = "LPN1"): java.nio.ByteBuffer {
        val data = java.nio.ByteBuffer.allocate(10)
            .put(marker.toByteArray()).putInt(length).put(1).put(2).array()
        return PanelFrame.read(DataInputStream(data.inputStream()))
    }

    @Test fun payloadAndBounds() {
        assertEquals(java.nio.ByteBuffer.wrap(byteArrayOf(1, 2)), read(2))
        for (length in listOf(0, -1, PanelFrame.MAX_BYTES + 1))
            assertThrows(IllegalArgumentException::class.java) { read(length) }
        assertThrows(IllegalArgumentException::class.java) { read(2, "LPN2") }
        assertThrows(EOFException::class.java) { read(4) }
        assertTrue(PanelFrame.checkSize(1080, 1920))
        assertFalse(PanelFrame.checkSize(1920, 1920))
        assertFalse(PanelFrame.checkSize(0, 5))
    }

    @Test fun animatedSourceIsDirectAndRewoundAcrossChunks() {
        val body = ByteArray(65539) { it.toByte() }
        val packet = java.nio.ByteBuffer.allocate(body.size + 8)
            .putInt(0x4c504e31).putInt(body.size).put(body).array()
        val source = PanelFrame.read(DataInputStream(packet.inputStream()))
        assertTrue(source.isDirect)
        assertEquals(0, source.position())
        assertEquals(body.size, source.remaining())
        assertEquals(java.nio.ByteBuffer.wrap(body), source)
    }
}
