package com.skycatslab.angelika

import java.io.OutputStream

internal object UsbHeartbeat {
    // The boot guardian checks the profile synchronously on a timer and on K.
    // The first H can itself trigger the scheduled check. Queue a second current
    // link sample before K so the guardian can service it between the two checks.
    // The UVC worker tests the actual USB connection independently for each H.
    private val renewal = byteArrayOf('H'.code.toByte(), 'H'.code.toByte(), 'K'.code.toByte())

    fun send(out: OutputStream, verified: Boolean) {
        if (verified) out.write(renewal) else out.write('H'.code)
        out.flush()
    }
}
