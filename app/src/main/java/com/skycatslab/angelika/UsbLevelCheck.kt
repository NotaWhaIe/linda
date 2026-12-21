package com.skycatslab.angelika

import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/** Optional one-shot diagnostic for a debug call. Only one-second totals leave this class. */
internal class UsbLevelCheck private constructor() {
    companion object {
        fun once(cache: File): UsbLevelCheck? {
            val marker = File(cache, "usb-level-once")
            return if (marker.isFile && System.currentTimeMillis()-marker.lastModified() in 0L..90000L &&
                marker.delete()) UsbLevelCheck() else null
        }
    }

    private val squares = LongArray(2)
    private val peak = IntArray(2)
    private var blocks = 0

    fun measure(data: ByteArray, processed: Boolean) {
        if (blocks >= 1500) return
        val index = if (processed) 1 else 0
        for (i in data.indices step 2) {
            val v = (data[i].toInt() and 255) or (data[i+1].toInt() shl 8)
            squares[index] += v.toLong()*v
            peak[index] = maxOf(peak[index], abs(v))
        }
        if (processed && ++blocks % 100 == 0) {
            val input = sqrt(squares[0]/48000.0).toInt()
            val output = sqrt(squares[1]/48000.0).toInt()
            android.util.Log.i("LindaUsbLevel",
                "sec=${blocks/100} in=$input out=$output peakIn=${peak[0]} peakOut=${peak[1]}")
            squares.fill(0)
            peak.fill(0)
        }
    }
}
