package com.skycatslab.angelika

/** Only advance faster when the UI has exposed a different verified action. */
internal class VoiceLaunchPacing {
    val pollMs = 220L
    val minScanIntervalMs = 150L
    private var lastStep: String? = null
    private var lastActionAt = 0L

    fun allow(step: String, now: Long, complete: Boolean = true): Boolean {
        // A missing title on a partially loaded page is not evidence that we
        // should leave it. Keep the original pacing for large, truncated chats.
        if (!complete && (step == "leave_project" || step == "open_explore")) return false
        val delay = if (complete && step != lastStep) 180L else 800L
        if (lastStep != null && now - lastActionAt < delay) return false
        lastStep = step
        lastActionAt = now
        return true
    }
}
