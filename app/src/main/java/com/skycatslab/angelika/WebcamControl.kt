package com.skycatslab.angelika

/** A click latches manual mode. Stopping a session rejects its remaining heartbeats. */
internal class WebcamControl {
    enum class Action { START, STOP, NONE }
    private var blocked: String? = null
    private var current: String? = null
    private var lastSession: String? = null
    private var stoppedAt = -1L
    var manual = false
        private set

    fun poll(line: String?, now: Long, running: Boolean): Action {
        val fields = line?.trim()?.split(" ")
        val stamp = fields?.firstOrNull()?.toLongOrNull()
        current = fields?.getOrNull(1)?.takeIf {
            fields.size == 2 && stamp != null && stamp in (now - 4)..(now + 2) &&
                it.matches(Regex("[a-f0-9]{16}"))
        }
        if (current != null) lastSession = current
        if (manual && running && current != null) blocked = current
        if (stoppedAt >= 0 && !running && now <= stoppedAt + 2 && current != null) blocked = current
        return when {
            running && !manual && current == null -> Action.STOP
            !running && current != null && current != blocked -> Action.START
            else -> Action.NONE
        }
    }

    fun begin(fromPhone: Boolean) { manual = fromPhone }
    fun stop(now: Long = -1L, temporary: Boolean = false, requestedSession: String? = null) {
        // A foreground or UVC gap ends capture, but does not reject the next
        // fresh request from the same paired stream. Preserve any explicit veto.
        if (temporary && !manual) return
        stoppedAt = if (manual && current == null) now else -1L
        (requestedSession ?: current ?: lastSession)?.let { blocked = it }
        manual = false
    }
}
