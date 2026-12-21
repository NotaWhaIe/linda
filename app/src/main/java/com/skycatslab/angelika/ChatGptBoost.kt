package com.skycatslab.angelika

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.concurrent.thread

/** Redmi Android 10 audio policy. Never guess a session from the recording ID. */
internal object VoiceTrack {
    const val MAX_GAIN_DB = 6
    // Called off the main thread. Never infer the playback session from the recorder.
    fun current(context: Context): Int? {
        if (context.checkSelfPermission(Manifest.permission.DUMP) != PackageManager.PERMISSION_GRANTED) return null
        val uid = context.packageManager.getPackageUid(ChatGptUiMonitor.TARGET, 0)
        val process = ProcessBuilder("/system/bin/dumpsys", "-t", "2", "media.audio_policy")
            .redirectErrorStream(true).start()
        return try {
            val dump = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0 && !dump.contains("Permission Denial"))
            find(dump, uid)
        } finally {
            process.destroy()
        }
    }
    private val client = Regex("""(?m)^\s*Client \d+:\s*$""")
    private val identity = Regex("""- Port Id: \d+ Session Id: (\d+) UID: (\d+)""")
    private val speech = Regex("""- Attributes: \{ Content type: AUDIO_CONTENT_TYPE_SPEECH Usage: AUDIO_USAGE_VOICE_COMMUNICATION .*""")

    fun find(dump: String, uid: Int): Int? {
        val outputs = dump.substringAfter("Outputs dump:", "").substringBefore("Inputs dump:", "")
        val candidates = mutableSetOf<Int>()
        val excluded = mutableSetOf<Int>()
        for (block in client.split(outputs).drop(1)) {
            val fields = block.trimStart().lineSequence().map { it.trim() }
                .takeWhile { it.startsWith("- ") }.toList()
            val match = fields.firstOrNull()?.let { identity.matchEntire(it) } ?: continue
            val session = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: continue
            if (match.groupValues[2].toIntOrNull() != uid || fields.none { speech.matches(it) } ||
                fields.none { it.startsWith("- Stream: 0 ") }) {
                excluded.add(session)
            } else if ("- State: Active" in fields) candidates.add(session)
        }
        return (candidates - excluded).singleOrNull()
    }

    // null means that Android's normal volume control should handle the step.
    fun step(db: Int, up: Boolean, atMax: Boolean): Int? = when {
        !atMax -> null
        up -> (db + 3).coerceAtMost(MAX_GAIN_DB)
        db > 0 -> db - 3
        else -> null
    }
}

/** Main-thread lifetime belongs to one Jarvis panel. Only the diagnostic read runs off-thread. */
internal class ChatGptBoost(
    private val context: Context,
    private val eligible: () -> Boolean,
    private val changed: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var effect: LoudnessEnhancer? = null
    private var session = 0
    private var scanning = false
    private var nextScan = 0L
    var requested = 0
        private set
    var applied = 0
        private set
    var error: String? = null
        private set

    fun select(db: Int) {
        if (db == 0) return stop()
        if (db == requested && db == applied) return
        if (context.checkSelfPermission(Manifest.permission.DUMP) != PackageManager.PERMISSION_GRANTED) {
            return fail("permission", "Нет доступа к аудио")
        }
        error = null
        requested = db
        nextScan = 0
        refresh()
    }

    fun refresh() {
        if (requested == 0 || scanning || SystemClock.elapsedRealtime() < nextScan) return
        scanning = true
        thread(name = "JarvisVoiceTrack", isDaemon = true) {
            val id = runCatching { VoiceTrack.current(context) }
            main.post {
                scanning = false
                if (requested == 0) return@post
                if (!runCatching(eligible).getOrDefault(false)) {
                    stop()
                    changed()
                    return@post
                }
                val previous = applied
                if (id.isFailure) {
                    fail("policy", "Усиление недоступно")
                } else {
                    val track = id.getOrNull()
                    if (track == null) {
                        // Voice can connect before playback starts. Keep the latest button
                        // choice while waiting, but never attach to an unverified session.
                        release()
                    } else {
                        applyGain(track)
                    }
                }
                nextScan = SystemClock.elapsedRealtime() + if (applied > 0) 1700L else 500L
                if (applied != previous || error != null) changed()
            }
        }
    }

    private fun applyGain(track: Int) {
        try {
            if (track != session) {
                release()
                effect = LoudnessEnhancer(track)
                session = track
            }
            val current = checkNotNull(effect)
            check(current.hasControl())
            val target = requested * 100 // Android uses millibels.
            if (applied == requested && current.enabled && current.targetGain == target.toFloat()) return
            current.setTargetGain(target)
            current.enabled = true
            check(current.enabled && current.targetGain == target.toFloat())
            applied = requested
            MonitorLog.add(context, "VOICE_BOOST session=$track gainDb=$applied")
        } catch (e: RuntimeException) {
            fail(e.javaClass.simpleName, "Усиление недоступно")
        }
    }

    private fun fail(reason: String, message: String) {
        stop()
        error = message
        MonitorLog.add(context, "VOICE_BOOST_FAILED reason=$reason")
    }

    private fun release() {
        val current = effect ?: return
        runCatching { if (current.hasControl()) current.enabled = false }
        runCatching { current.release() }
        MonitorLog.add(context, "VOICE_BOOST_OFF session=$session")
        effect = null
        session = 0
        applied = 0
    }

    fun stop() {
        requested = 0
        error = null
        release()
    }
}
