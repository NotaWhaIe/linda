package com.skycatslab.angelika

/** Rebinding the USB functions also produces a short disconnect.
 * Never loop on a failed switch or take over a manually selected profile. */
internal class UsbAttachment {
    private var attempted = false
    private var absentSince: Long? = null
    private var approved = false
    private var statusAtLoss: Long? = null

    fun started() {
        statusAtLoss = null
        attempted = true
        absentSince = null
        approved = false
    }

    fun retry() { attempted = false }

    fun leave() {
        if (approved) retry()
        approved = false
    }

    fun eligible(now: Long, cable: Boolean, powered: Boolean, busy: Boolean, linked: Boolean,
                 status: Long = 0L): Boolean {
        if (linked) approved = true
        // A laptop reboot can retain USB power. Wait for a new desktop heartbeat
        // after the guardian has finished restoring ADB. Never retry a failed proof.
        if (!busy && approved) {
            approved = false
            statusAtLoss = status
        }
        if (!busy && status > 0 && statusAtLoss?.let { it != status } == true) {
            statusAtLoss = null
            retry()
        }
        if (!cable && !powered && (!busy || approved)) {
            val since = absentSince ?: now.also { absentSince = it }
            if (now - since >= 1200) retry()
        } else absentSince = null
        return !busy && !attempted && cable
    }
}
