package com.skycatslab.angelika

import kotlin.math.log10
import kotlin.math.roundToInt

/** Single USB writer. The UI only reads complete 80 ms windows, never PCM. */
internal class UsbMicMeter {
    private data class Reading(val revision: Int, val id: Int, val at: Long, val db: Int)
    @Volatile private var last: Reading? = null
    private var squares = 0L
    private var blocks = 0
    private var previous = 0L

    fun reset() {
        last = null
        squares = 0
        blocks = 0
        previous = 0
    }

    /** Called after a successful write of one 10 ms mono PCM16-LE packet. */
    fun sent(pcm: ByteArray, revision: Int, id: Int, now: Long) {
        if (now - previous > 250) reset()
        previous = now
        for (i in pcm.indices step 2) {
            val sample = (pcm[i].toInt() and 255) or (pcm[i+1].toInt() shl 8)
            squares += sample.toLong() * sample
        }
        if (++blocks < 8) return
        val power = squares.toDouble() / (blocks * 480) / (32768.0 * 32768.0)
        val db = if (squares == 0L) SILENCE else (10 * log10(power)).roundToInt()
        last = Reading(revision, id, now, db)
        squares = 0
        blocks = 0
    }

    fun read(revision: Int, demand: UsbDemand, now: Long): Int? {
        val sample = last ?: return null
        return sample.db.takeIf {
            demand.sound && demand.mic && demand.id == sample.id &&
                revision == sample.revision && now - sample.at in 0L..250L
        }
    }

    companion object {
        const val SILENCE = -200  // A single nonzero sample in 3840 is at least -126 dBFS.
        // 12 segments, 6 dB each. A -60 dBFS signal lights two.
        fun fraction(db: Int) = ((db + 72) / 72f).coerceIn(0f, 1f)
    }
}
