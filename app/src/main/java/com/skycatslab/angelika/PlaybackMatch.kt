package com.skycatslab.angelika

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sqrt

/** Comparable log band powers, not a waveform. One row per 20 ms, 250 to 3250 Hz. */
internal object PlaybackMatch {
    const val BANDS = 12
    const val FRAME_MS = 20
    private const val N = 320
    private val hann = DoubleArray(N) { 0.5 - 0.5 * cos(2 * PI * it / (N - 1)) }
    private val coeff = DoubleArray(BANDS * 5) { 2 * cos(2 * PI * (it + 5) / N) }

    fun features(pcm: ByteArray, offset: Int): IntArray {
        val x = DoubleArray(N) {
            val p = offset + it * 2
            ((pcm[p].toInt() and 255) or (pcm[p+1].toInt() shl 8)) * hann[it]
        }
        // Goertzel power for five adjacent 50 Hz bins per band.
        return IntArray(BANDS) { band ->
            var power = 0.0
            for (bin in band * 5 until band * 5 + 5) {
                val c = coeff[bin]
                var a = 0.0
                var b = 0.0
                for (v in x) {
                    val y = v + c * a - b
                    b = a
                    a = y
                }
                power += a*a + b*b - c*a*b
            }
            (10 * log10(1.0 + power.coerceAtLeast(0.0))).toInt()
        }
    }

    // Subtract each channel's stationary colour and each frame's loudness.
    // Thus a coincident volume change alone cannot identify the speaker.
    private fun centered(rows: List<IntArray>, start: Int, size: Int): DoubleArray {
        val mean = DoubleArray(BANDS)
        val out = DoubleArray(size * BANDS)
        for (i in 0 until size) {
            val row = rows[start+i]
            val level = row.average()
            for (j in 0 until BANDS) {
                val value = row[j] - level
                out[i*BANDS+j] = value
                mean[j] += value / size
            }
        }
        for (i in out.indices) out[i] -= mean[i % BANDS]
        return out
    }

    fun similarity(mic: List<IntArray>, output: List<IntArray>): Double {
        val n = mic.size
        if (n < 12 || output.size < n) return 0.0
        val x = centered(mic, 0, n)
        val xx = x.sumOf { it*it }
        if (xx < 4 * x.size) return 0.0
        var best = 0.0
        for (start in 0..output.size-n) {
            val y = centered(output, start, n)
            var xy = 0.0
            var yy = 0.0
            for (i in x.indices) {
                xy += x[i]*y[i]
                yy += y[i]*y[i]
            }
            if (yy >= 4 * y.size) best = maxOf(best, xy / sqrt(xx * yy))
        }
        return best
    }

    const val ECHO_THRESHOLD = 0.54
}

/** Vosk times refer to all samples fed to this decoder, including previous utterances. */
internal data class WakeRegion(val start: Int, val end: Int, val frames: Int) {
    // Keep a little context for consonants. Pad with silence instead of adjacent video speech.
    fun padded(pcm: ByteArray): ByteArray {
        require(pcm.size == frames * 640)
        val left = (start - 2).coerceAtLeast(0) * 640
        val right = (end + 1).coerceAtMost(frames) * 640
        return pcm.copyInto(ByteArray(right - left + 7680), 3840, left, right)
    }

    companion object {
        fun locate(fedChunks: Long, frames: Int, from: Double, to: Double): WakeRegion? {
            if (!from.isFinite() || !to.isFinite() || from < 0 || to <= from) return null
            val base = fedChunks * 5 - frames
            val start = Math.round(from * 50) - base
            val end = Math.round(to * 50) - base
            if (start < -3 || end > frames + 1 || end - start < 12 || end <= 0) return null
            return WakeRegion(start.coerceAtLeast(0).toInt(), end.coerceAtMost(frames.toLong()).toInt(), frames)
        }
    }
}
