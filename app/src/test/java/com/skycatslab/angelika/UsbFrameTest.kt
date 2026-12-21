package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class UsbFrameTest {
    @Test fun yuyvAndOrientation() {
        val nv = ByteArray(320*240*3/2) { (it%251).toByte() }
        val out = ByteArray(320*240*2)
        val n = 320*240
        UsbFrame.convert(nv,320,240,0,out)
        for (i in 0 until n step 2) {
            assertEquals(nv[i],out[2*i])
            assertEquals(nv[i+1],out[2*i+2])
            val c = n+i/640*320+i%320
            assertEquals(nv[c+1],out[2*i+1])
            assertEquals(nv[c],out[2*i+3])
        }
        UsbFrame.convert(nv,320,240,180,out)
        assertEquals(nv[n-1],out[0])
        UsbFrame.convert(nv,320,240,90,out)
        assertEquals(16,out[0].toInt())
        assertEquals(nv[239*320],out[140])
        UsbFrame.convert(nv,320,240,270,out)
        assertEquals(nv[319],out[140])
    }
    @Test fun statusRequiresActualProgress() {
        assertEquals(UsbDemand.OFF,UsbDemand.parse("0 1 1 1 1"))
        assertFalse(UsbDemand.parse("1 0 1 1 1").sound)
        assertFalse(UsbDemand.parse("1 5 1 0 1").mic)
        assertFalse(UsbDemand.parse("1 5 1 1 0").sound)
        assertTrue(UsbDemand.parse("1 5 1 1 1").sound)
        assertTrue(runCatching { UsbDemand.parse("1 5 2 1 1") }.isFailure)
    }
    @Test(expected=IllegalArgumentException::class)
    fun rejectShortFrame() = UsbFrame.convert(ByteArray(2),320,240,0,ByteArray(153600))
}
