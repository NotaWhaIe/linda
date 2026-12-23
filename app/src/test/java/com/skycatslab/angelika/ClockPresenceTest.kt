package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class ClockPresenceTest {
    @Test fun weakIsolatedDetectionsCannotKeepAnEmptyDeskLit() {
        val clock = ClockPresence(0L)
        for (i in 1..10) clock.observe(i * 2_500L, if (i % 3 == 0) 0.34f else 0.01f)
        assertTrue(clock.dark)
    }

    @Test fun sceneChangeOnlySchedulesAnalysis() {
        val scene = SceneChange()
        val pixels = ByteArray(320 * 240)
        assertTrue(scene.changed(pixels, 320, 240))
        assertFalse(scene.changed(pixels, 320, 240))
        pixels.fill(96, 0, 320 * 3)
        assertFalse(scene.changed(pixels, 320, 240))
        pixels.fill(96, 0, 320 * 24)
        assertTrue(scene.changed(pixels, 320, 240))
        assertFalse(scene.changed(pixels, 320, 240))
    }

    private fun empty() = ClockPresence(0L).apply {
        for (i in 1..8) observe(i * 2_500L, 0.02f)
        assertTrue(dark)
    }

    @Test fun stationaryProfileNeedsNeitherFaceNorMotion() {
        val clock = ClockPresence(0L)
        for (i in 1..1440) {
            clock.observe(i * 2_500L, 0.74f)
            assertFalse(clock.dark)
        }
    }

    @Test fun leaveAfterGraceThenReturnAutomatically() {
        val clock = ClockPresence(0L)
        clock.observe(1_000L, 0.8f)
        for (i in 1..7) clock.observe(1_000L + i * 2_500L, 0f)
        assertFalse(clock.dark)
        clock.observe(21_000L, 0f)
        assertTrue(clock.dark)
        clock.observe(22_000L, 0.7f)
        assertTrue(clock.dark)
        assertTrue(clock.sampleDelayMs < 1_000L)
        clock.observe(22_500L, 0.8f)
        assertFalse(clock.dark)
        for (i in 1..8) clock.observe(22_500L + i * 2_500L, 0f)
        assertTrue(clock.dark)
    }

    @Test fun darkRoomAndAnIsolatedOrDuplicatedDetectionDoNotFlash() {
        val clock = empty()
        for (i in 21..3600) {
            clock.observe(i * 1000L, if (i % 5 == 0) 0.9f else 0f)
            clock.observe(i * 1000L, 1f)
            assertTrue(clock.dark)
        }
    }

    @Test fun repeatedPartialFigureWakesAndBriefOcclusionDoesNotDim() {
        val clock = empty()
        clock.observe(21_000L, 0.4f)
        clock.observe(21_500L, 0.4f)
        assertTrue(clock.dark)
        clock.observe(22_000L, 0.4f)
        for (i in 1..7) clock.observe(22_000L + i * 2500L, 0f)
        clock.observe(42_000L, 0.45f)
        assertFalse(clock.dark)
    }

    @Test fun lostCameraIsNotEvidenceAndCannotConfirmAnOldHit() {
        val clock = ClockPresence(0L)
        clock.observe(100_000L, 0f)
        assertFalse(clock.dark)
        val dark = empty()
        dark.observe(21_000L, 0.7f)
        dark.observe(32_000L, 0.9f)
        assertTrue(dark.dark)
        dark.touch(35_000L)
        assertFalse(dark.dark)
    }

    @Test fun ignoreTinyPeopleAndOtherClassesButKeepEdgeSilhouette() {
        val boxes = arrayOf(floatArrayOf(0f,0f,0.12f,0.1f), floatArrayOf(0f,0f,1f,1f),
            floatArrayOf(0.1f,0.8f,0.95f,1.1f))
        val classes = floatArrayOf(0f, 56f, 0f)
        val scores = floatArrayOf(1f, 0.95f, 0.62f)
        assertEquals(0f, personScore(boxes, classes, scores, 2))
        assertEquals(0.62f, personScore(boxes, classes, scores, 3))
    }

    @Test fun nv21ToRgbUsesFullRangeCorrectChannelOrderAndAllRotations() {
        val buf = ByteBuffer.allocate(320 * 320 * 3)
        val data = byteArrayOf(16, 235.toByte(), 90, 150.toByte(), -128, -128)
        fun first(rotation: Int): Int {
            nv21ToRgb(data, 2, 2, rotation, buf)
            return buf.get(0).toInt() and 255
        }
        assertEquals(listOf(0, 86, 156, 255), listOf(0, 90, 180, 270).map(::first))
        data[4] = 240.toByte()
        data[5] = 90
        assertTrue(first(0) > 160)
        assertEquals(0, buf.get(2).toInt())
    }
}
