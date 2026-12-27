package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class RamStatusTest {
    @Test fun splitAndGroupedRecordsStayIndependent() {
        val lines = DeskLines()
        val result = mutableListOf<String>()
        fun feed(text: String) = text.toByteArray().let { lines.feed(it, it.size) { line -> result.add(line) } }
        feed("first")
        feed(" line\nsecond\n\n")
        feed("x".repeat(129) + "\ncorrupt\u0000input\nok\n")
        assertEquals(listOf("first line", "second", "ok"), result)
    }

    @Test fun diagnosticsHaveAHardLimitAndClear() {
        val trace = TraceBuffer(6)
        trace.add("abc")
        trace.add("def")
        assertEquals("abcdef", trace.text())
        trace.add("0123")
        assertEquals("0123", trace.text())
        trace.add("1234567")
        assertEquals("234567", trace.text())
        trace.clear()
        assertEquals("", trace.text())
    }

    @Test fun onlyTransitionsAndFailuresPersist() {
        listOf("VOICE_ACTIVE_CONFIRMED atMs=0", "VOICE_END_CONFIRMED", "USB_NAME_FAILED type=x",
            "VOICE_LAUNCH_TIMEOUT elapsed=0", "CAPTURE_STOPPED").forEach { assertTrue(TraceBuffer.persist(it)) }
        listOf("AUDIO_REC_HEARTBEAT count=1", "DASHBOARD_SCREEN mode=CLOCK", "WINDOW text=ERROR",
            "VOICE_LAUNCH_TIMEOUT_ARMED timeoutMs=42",
            "VOICE_PROJECT_ROUTE step=start_voice success=true").forEach { assertFalse(TraceBuffer.persist(it)) }
    }

    @Test fun clockSkewCannotStartACommandButTransportCanWake() {
        val line = "1000 2 - 30 0000000000000001"
        assertTrue(DeskPipe.validSample(line))
        assertNull(DeskLink.parse(line, 997))
        assertNull(DeskLink.parse(line, 1026))
        assertFalse(DeskPipe.validSample("1000 101 - 30 0000000000000001"))
    }
}
