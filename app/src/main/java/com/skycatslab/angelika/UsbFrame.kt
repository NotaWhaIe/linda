package com.skycatslab.angelika

/** Fixed USB profile. Letterbox rotated NV21 without cutting off the preview. */
internal object UsbFrame {
    fun convert(src: ByteArray, w: Int, h: Int, rotation: Int, dst: ByteArray) {
        require(w in 2..8192 && h in 2..8192 && w%2 == 0 && h%2 == 0)
        require(src.size >= w*h*3/2 && dst.size == 320*240*2)
        require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270)
        val rw = if (rotation%180 == 0) w else h
        val rh = if (rotation%180 == 0) h else w
        val width = minOf(320, 240*rw/rh) and -2
        val height = minOf(240, 320*rh/rw) and -2
        val left = ((320-width)/2) and -2
        val top = (240-height)/2
        for (i in dst.indices step 2) { dst[i] = 16; dst[i+1] = -128 }
        for (y in 0 until height) {
            val v = y*rh/height
            for (x in 0 until width) {
                val u = x*rw/width
                val sx = when (rotation) { 0 -> u; 90 -> v; 180 -> w-1-u; else -> w-1-v }
                val sy = when (rotation) { 0 -> v; 90 -> h-1-u; 180 -> h-1-v; else -> u }
                val i = ((top+y)*320+left+x)*2
                dst[i] = src[sy*w+sx]
                val uv = w*h+sy/2*w+(sx and -2)
                dst[i+1] = src[uv+1-(x and 1)]
            }
        }
    }
}

internal data class UsbDemand(val linked: Boolean, val id: Int, val mic: Boolean,
                              val video: Boolean, val sound: Boolean, val audioId: Int = 0) {
    val micOnly get() = linked && id == 0 && audioId > 0
    companion object {
        val OFF = UsbDemand(false,0,false,false,false)
        fun parse(line: String): UsbDemand {
            val p = line.split(' ').map { it.toInt() }
            require(p.size in 5..6 && p[1] >= 0 && listOf(0,2,3,4).all { p[it] in 0..1 })
            val audioId = p.getOrElse(5) { 0 }
            require(audioId >= 0 && (p.size == 5 || (audioId > 0) == (p[2] == 1)))
            if (p[0] == 0) return OFF
            val video = p[1] != 0 && p[3] == 1
            val mic = video && p[2] == 1
            return UsbDemand(true,p[1],mic,video,(mic || p[1] == 0 && audioId > 0) && p[4] == 1,audioId)
        }
    }
}
