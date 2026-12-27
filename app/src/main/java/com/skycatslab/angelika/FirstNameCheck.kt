package com.skycatslab.angelika

/** A confusable transcript permits a retry, never a launch. Keep competitors in the grammar. */
internal object FirstNameCheck {
    private const val SINGLE = """["джарвис","джонс","джой","джо","без","сервис","сервиса","сервер","завис","запись","держись","жарко","привет","[unk]"]"""
    private const val SPLIT = """["джарвис","джонс","сервис","сервиса","сервер","завис","запись","держись","жарко","привет","[unk]"]"""

    // Two short pieces ending in a sibilant can be a single name. Do not feed
    // the isolated pieces back as expected words in that second pass.
    private val split = Regex("""дж[ао][йр]? [вб]?[ие]?[сз]""")
    private val single = Regex("""(?:дж[ао]р?в[ие][сз]|жарв[ие][сз]|джойс)""")

    // Little headroom is needed for quiet speech. Leave silence, loud speech
    // and all original PCM (including pre-roll for the next owner) intact.
    fun rms(pcm: ByteArray): Double {
        if (pcm.size < 2) return 0.0
        var energy = 0.0
        for (i in 0 until pcm.lastIndex step 2) {
            val value = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 255)
            energy += value.toDouble() * value
        }
        return kotlin.math.sqrt(energy / (pcm.size / 2)) / 32768.0
    }

    fun decoderInput(pcm: ByteArray, rms: Double = rms(pcm)): ByteArray {
        if (rms !in 0.0015..0.10) return pcm
        val mix = minOf(1.0, (rms - .0015) / .004, (.10 - rms) / .06)
        val gain = 1.0 + 0.41 * mix
        val out = ByteArray(pcm.size)
        for (i in pcm.indices step 2) {
            val value = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 255)
            val v = (value * gain).toInt()
            if (v !in -32768..32767) return pcm
            out[i] = v.toByte()
            out[i + 1] = (v shr 8).toByte()
        }
        return out
    }

    fun candidate(text: String, pause: Double) = pause >= 1.5 && text != "джарвис" &&
        (text == "джонс" || text == "джо" || single.matches(text) || split.matches(text))

    fun grammar(text: String) = if (split.matches(text)) SPLIT else SINGLE

    fun confirmed(text: String, confidence: Double, seconds: Double) =
        text == "джарвис" && confidence in 0.80..1.0 && seconds in 0.30..1.15

    // Timestamps count from the creation of this decoder. Keep up to 200 ms
    // of context on each side without borrowing samples from an earlier owner.
    fun clip(history: List<ByteArray>, fed: Long, start: Double, end: Double): ByteArray? {
        if (history.isEmpty() || start < 0 || end - start !in 0.25..1.15 || end > fed / 10.0) return null
        val base = fed - history.size
        val left = kotlin.math.floor(start * 10).toLong() - base
        val right = kotlin.math.ceil(end * 10).toLong() - base
        if (left < 0 || right > history.size || right <= left) return null
        val from = maxOf(0, left.toInt() - 2)
        val to = minOf(history.size, right.toInt() + 2)
        val size = history.first().size
        return ByteArray((to - from) * size).also { pcm ->
            // Match the first pass per 100 ms block, without changing the raw handoff audio.
            for (i in from until to) decoderInput(history[i]).copyInto(pcm, (i - from) * size)
        }
    }
}
