package com.skycatslab.angelika

import org.junit.Test
import org.junit.Assert.*

class LocalUsbTest {
    @Test fun denialBeforeAndAfterReady() {
        for (mode in LocalUsb.entries) {
            assertNull(mode.failure(0, true))
            assertTrue(mode.failure(13, false)!!.contains("Magisk"))
            assertFalse(mode.failure(13, true)!!.contains("Magisk"))
            assertTrue(mode.failure(19, true)!!.contains("ADB"))
        }
    }

    @Test fun onlyMiuiChooserFocus() {
        val pattern = Regex(LocalUsb.CHOOSER)
        val match = "  mCurrentFocus=Window{dac4edd u0 com.android.settings/com.android.settings.Settings\$UsbDetailsActivity}"
        assertTrue(pattern.matches(match))
        assertFalse(pattern.matches(match.replace("u0", "u1")))
        assertFalse(pattern.matches(match.replace("mCurrentFocus", "mFocusedApp")))
        assertFalse(pattern.matches(match.replace("com.android.settings/", "other/")))
        assertFalse(pattern.matches(match.replace("UsbDetailsActivity", "OtherActivity")))
    }

    @Test fun noFallback() {
        for (msg in listOf(null, "READY adb", "READY none", "PROVE", "READY video-adb ", "READY call-mtp")) {
            for (mode in LocalUsb.entries) assertNull(mode.grant(msg))
        }
        for (start in listOf("adb", "none")) {
            assertEquals('V', LocalUsb.VIDEO.grant("READY video-$start"))
            assertNull(LocalUsb.CALL.grant("READY video-$start"))
            assertEquals('C', LocalUsb.CALL.grant("READY call-$start"))
            assertNull(LocalUsb.VIDEO.grant("READY call-$start"))
        }
    }
}
