package com.skycatslab.angelika

/** Monotonic time. Only successful, distinct camera samples count as observations. */
internal class ClockPresence(private var seenAt: Long) {
    companion object {
        const val DARK_POLL_MS = 650L
    }
    var dark = false
        private set
    private var hits = 0
    private var last = Long.MIN_VALUE
    private var misses = 0

    fun touch(now: Long) {
        dark = false
        seenAt = now
        hits = 0
        misses = 0
    }

    fun observe(now: Long, score: Float) {
        require(score in 0f..1f)
        if (last != Long.MIN_VALUE) {
            if (now - last < 250L) return
            if (now - last > 6_000L) {
                hits = 0
                misses = 0
            }
        }
        last = now
        if (score >= 0.32f) {
            hits++
            // An isolated weak classification of an empty chair must not reset the grace period.
            if (!dark && (score >= 0.5f || hits >= 2) ||
                hits >= 3 || (hits >= 2 && score >= 0.5f)) touch(now)
        } else {
            hits = 0
            misses++
            if (misses >= 4 && now - seenAt >= 20_000L) dark = true
        }
    }

    val sampleDelayMs: Long get() = when {
        !dark -> 2_500L
        hits > 0 -> 300L
        else -> DARK_POLL_MS
    }
}

/** Skip expensive inference only during an unchanged, dark interval. This 16-bin
 * histogram contains no spatial information. It can request a scan, never wake
 * the screen. A full scan is mandatory at least every few seconds regardless. */
internal class SceneChange {
    private val previous = IntArray(16)
    private val current = IntArray(16)

    fun changed(nv21: ByteArray, width: Int, height: Int): Boolean {
        current.fill(0)
        var samples = 0
        for (y in 0 until height step 4) {
            for (x in 0 until width step 4) {
                current[(nv21[y * width + x].toInt() and 255) shr 4]++
                samples++
            }
        }
        var delta = 0
        for (i in current.indices) delta += kotlin.math.abs(current[i] - previous[i])
        if (delta * 10 < samples) return false
        current.copyInto(previous)
        return true
    }
}

/** COCO person (class zero). Reject tiny background detections, keep partial figures at edges. */
internal fun personScore(
    boxes: Array<FloatArray>, classes: FloatArray, scores: FloatArray, count: Int
): Float {
    var best = 0f
    for (i in 0 until count) {
        if (classes[i] != 0f) continue
        val b = boxes[i]
        val height = b[2].coerceIn(0f, 1f) - b[0].coerceIn(0f, 1f)
        val width = b[3].coerceIn(0f, 1f) - b[1].coerceIn(0f, 1f)
        if (height >= 0.18f && height * width >= 0.03f) best = maxOf(best, scores[i])
    }
    return best
}
