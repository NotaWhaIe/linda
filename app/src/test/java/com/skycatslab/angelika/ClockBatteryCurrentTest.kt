package com.skycatslab.angelika

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class ClockBatteryCurrentTest {
    private class Reader(data: String) : Process() {
        val requests = ByteArrayOutputStream()
        private val readings = data.byteInputStream()
        private var closed = false
        override fun getOutputStream() = requests
        override fun getInputStream() = readings
        override fun getErrorStream() = "".byteInputStream()
        override fun destroy() { closed = true }
        override fun isAlive() = !closed
        override fun waitFor() = 0
        override fun exitValue() = 0
    }

    @Test fun reusesReaderAndReleasesItOnUnplugAndExit() = runBlocking {
        val opened = mutableListOf<Reader>()
        ClockBatteryCurrent { Reader("-547800\n0\n773200\n").also { opened.add(it) } }.use {
            assertNull(it.read(0))
            assertTrue(opened.isEmpty())
            assertEquals(-547800, it.read(2))
            assertEquals(0, it.read(2))
            assertEquals(773200, it.read(2))
            assertEquals("now\nnow\nnow\n", opened.single().requests.toString())
            assertNull(it.read(0))
            assertFalse(opened.single().isAlive)
            assertEquals(-547800, it.read(2))
        }
        assertEquals(2, opened.size)
        assertFalse(opened.last().isAlive)
    }

    @Test fun replacesAReaderThatExitedWhileClockWasSuspended() = runBlocking {
        val first = Reader("742400\n")
        val second = Reader("-547800\n")
        val readers = listOf(first, second).iterator()
        ClockBatteryCurrent { readers.next() }.use {
            assertEquals(742400, it.read(2))
            first.destroy()
            assertEquals(-547800, it.read(2))
        }
        assertFalse(second.isAlive)
    }

    @Test fun rejectsBrokenOrIncompleteReadingsAndDiscardsTheSession() = runBlocking {
        for (data in listOf("err\n", "-2147483648\n", "500")) {
            val reader = Reader(data)
            var attempts = 0
            ClockBatteryCurrent { attempts++; reader }.use {
                assertNull(it.read(2))
                assertFalse(reader.isAlive)
                assertNull(it.read(2))
                assertEquals(1, attempts)
            }
        }
    }

    @Test fun doesNotRetryDeniedAccessEveryRefresh() = runBlocking {
        var attempts = 0
        ClockBatteryCurrent { attempts++; throw IOException("denied") }.use {
            repeat(3) { _ -> assertNull(it.read(2)) }
            assertEquals(1, attempts)
        }
    }
}
