package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random
import kotlin.math.PI
import kotlin.math.sin

class PlaybackMatchTest {
    @Test fun laterWordExcludesAdjacentSpeechAndStaleSamples() {
        val region = requireNotNull(WakeRegion.locate(1040, 150, 102.0, 102.6))
        assertEquals(50, region.start)
        assertEquals(80, region.end)
        val trimmed = region.padded(ByteArray(150 * 640) { 1 })
        assertEquals(33 * 640, trimmed.count { it.toInt() == 1 })
        assertEquals(7680, trimmed.count { it.toInt() == 0 })
        assertNull(WakeRegion.locate(1040, 150, 96.0, 96.6))
        assertNull(WakeRegion.locate(1040, 150, 103.8, 104.5))
    }

    private fun words(seed: Int): List<IntArray> {
        val random = Random(seed)
        return List(30) { IntArray(12) { random.nextInt(45, 98) } }
    }

    @Test fun delayedSpeakerWithDifferentGainAndFrequencyResponse() {
        val pc = words(8)
        val mic = pc.map { row -> IntArray(12) { row[it] - 25 + it } }
        assertTrue(PlaybackMatch.similarity(mic, words(6) + pc + words(2)) > 0.99)
    }

    @Test fun independentSpeakerOverVideo() {
        // Mix waveforms before the band transform. Simulate transmission delay,
        // moderate room reflections and two independent pitch sequences.
        val rng = Random(48)
        fun source(): DoubleArray {
            val hz = List(12) { rng.nextInt(130, 300) }
            return DoubleArray(320 * 36) { i ->
                val angle = 2 * PI * hz[i / 960] * i / 16000
                sin(angle) + 0.6 * sin(3 * angle) + 0.3 * sin(7 * angle)
            }
        }
        val pc = source()
        val person = source()
        fun frames(sample: (Int) -> Double): List<IntArray> {
            val pcm = ByteArray(2 * pc.size)
            for (i in pc.indices) {
                val s = (3000 * sample(i)).toInt()
                pcm[2*i] = s.toByte()
                pcm[2*i+1] = (s shr 8).toByte()
            }
            return List(36) { PlaybackMatch.features(pcm, it * 640) }
        }
        val ref = frames { pc[it] }
        for (lag in listOf(80, 160, 240)) {
            fun echo(i: Int) = pc.getOrElse(i-lag) { 0.0 } + 0.2 * pc.getOrElse(i-lag-70) { 0.0 }
            val speaker = frames { echo(it) }.drop(2).take(30)
            assertTrue(PlaybackMatch.similarity(speaker, ref) >= PlaybackMatch.ECHO_THRESHOLD)
            val both = frames { person[it] + 0.4 * echo(it) }.drop(2).take(30)
            assertTrue(PlaybackMatch.similarity(both, ref) < PlaybackMatch.ECHO_THRESHOLD)
        }
    }

    @Test fun silenceMissingOrShortPlaybackCannotVeto() {
        val mic = words(6)
        assertEquals(0.0, PlaybackMatch.similarity(mic, emptyList()), 0.0)
        assertEquals(0.0, PlaybackMatch.similarity(mic, List(50) { IntArray(12) }), 0.0)
        assertEquals(0.0, PlaybackMatch.similarity(mic.take(10), mic), 0.0)
        assertArrayEquals(IntArray(12), PlaybackMatch.features(ByteArray(640), 0))
    }
}
