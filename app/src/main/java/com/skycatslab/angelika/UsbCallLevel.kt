package com.skycatslab.angelika

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One local call, mono S16_LE at 48 kHz. Process each complete 10 ms block in place. */
internal class UsbCallLevel {
    private val samples = DoubleArray(480)
    private val levels = DoubleArray(50)
    private var cursor = 0
    private var count = 0
    private var dc = 0.0
    private var noise = 12.0
    private var envelope = 0.0
    private var gain = 1.0
    private var hold = 0
    private var limiter = 1.0

    fun reset() {
        samples.fill(0.0)
        levels.fill(0.0)
        cursor = 0
        count = 0
        dc = 0.0
        noise = 12.0
        envelope = 0.0
        gain = 1.0
        hold = 0
        limiter = 1.0
    }

    fun process(pcm: ByteArray) {
        require(pcm.size == 960)
        var energy = 0.0
        var peak = 0.0
        for (i in samples.indices) {
            val v = (pcm[2*i].toInt() and 255) or (pcm[2*i+1].toInt() shl 8)
            // First-order high pass near 70 Hz. Remove offsets before measuring or boosting.
            dc += 0.00912 * (v - dc)
            val x = v - dc
            samples[i] = x
            energy += x*x
            peak = max(peak, abs(x))
        }
        val rms = sqrt(energy / samples.size)
        // Learn steady background at any level, not the slowly varying level of a phrase.
        levels[cursor] = rms
        cursor = (cursor+1) % levels.size
        count = min(count+1, levels.size)
        val mean = levels.sum() / count
        var variance = 0.0
        for (i in 0 until count) {
            val delta = levels[i] - mean
            variance += delta*delta
        }
        val steady = variance <= count * mean*mean * 0.18*0.18
        if (count == levels.size && steady) noise = mean
        else if (rms < noise) noise += (rms-noise)*0.20
        val active = !steady && rms > max(45.0, noise * 2.0)
        envelope = max(if (active) rms else 0.0, envelope * 0.96)
        if (active) {
            hold = 12
        } else if (hold > 0) hold--
        // Aim for about -21 dBFS on strong syllables. Do not chase pauses or hard-mute consonants.
        val target = when {
            active -> (2900.0 / envelope).coerceIn(0.1, 16.0)
            hold > 0 -> gain
            else -> 1.0
        }
        val next = gain + (target - gain) * when {
            !active -> 0.13
            target < gain -> 0.65
            else -> 0.14
        }
        // Use the entire available block for peak protection, without queuing another block.
        val safe = 25000.0 / max(peak * max(gain, next), 1.0)
        val endLimit = min(safe, limiter + (1.0 - limiter) * 0.085)
        val step = (next - gain) / samples.size
        val limitStep = (endLimit - limiter) / samples.size
        for (i in samples.indices) {
            val y = samples[i] * (gain + (i+1)*step) * (limiter + (i+1)*limitStep)
            // Soft knee also covers a sudden peak at sample zero after a quiet block.
            val excess = abs(y) - 22000.0
            val out = if (excess <= 0.0) y else Math.copySign(
                22000.0 + 5000.0 * excess / (5000.0 + excess), y)
            val s = out.roundToInt()
            pcm[2*i] = s.toByte()
            pcm[2*i+1] = (s shr 8).toByte()
        }
        gain = next
        limiter = endLimit
    }
}
