package com.skycatslab.angelika

/** Callers hold MonitorLog's lock. Never flush routine diagnostics on exit. */
internal class TraceBuffer(private val capacity: Int = 128_000) {
    private val lines = java.util.ArrayDeque<String>()
    private var size = 0

    fun add(line: String) {
        val entry = line.takeLast(capacity)
        while (size + entry.length > capacity) size -= lines.removeFirst().length
        lines.addLast(entry)
        size += entry.length
    }

    fun clear() {
        lines.clear()
        size = 0
    }

    fun text() = lines.joinToString("")

    companion object {
        private val transitions = setOf(
            "VOICE_ACTIVE_CONFIRMED", "VOICE_END_CONFIRMED", "NATIVE_END_CONFIRMED",
            "USER_EXIT_MIC_RELEASED_SERVICE_STOPPED", "USER_EXIT_AFTER_RELEASE",
            "ACCESSIBILITY_UI_STATE_CHANGED", "CAPTURE_STARTED", "CAPTURE_STOPPED",
            "USB_NAME_ARMED", "WAKE_REFERENCE_READY", "USB_NAME_RECOGNIZED",
            "USB_NAME_CANCELLED_BEFORE_START", "VOICE_EXIT_VERIFIED"
        )
        private val failures = setOf("FAILED", "FAILURE", "ERROR", "DENIED", "TIMEOUT",
            "EXCEPTION", "CRASH", "UNAVAILABLE")

        fun persist(message: String): Boolean {
            val event = message.substringBefore(' ').substringBefore(':')
            if (event == "VOICE_LAUNCH_TIMEOUT_ARMED") return false
            return event in transitions || event.split('_').any { it in failures }
        }
    }
}
