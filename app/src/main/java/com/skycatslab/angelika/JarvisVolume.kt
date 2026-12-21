package com.skycatslab.angelika

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.roundToInt

/** One opportunity per confirmed call. Routing may settle after the voice UI appears. */
internal class VoiceVolumeSession {
    private var pending = true
    private var original: Int? = null
    private var nextProfile: Int? = null

    fun takeStartupGainDb(elapsedMs: Long, speaker: Boolean, manual: Boolean): Int? {
        if (manual || elapsedMs !in 0L..5000L) pending = false
        if (!pending || !speaker) return null
        pending = false
        return VoiceTrack.MAX_GAIN_DB
    }

    fun rememberSpeaker(level: Int) {
        original = level
    }

    fun deferProfile(level: Int): Boolean {
        if (original == null) return false
        nextProfile = level
        return true
    }

    fun restoreLevel(current: Int): Int? =
        nextProfile ?: original?.takeIf { it < current }
}

/** ChatGPT uses USAGE_VOICE_COMMUNICATION on the Redmi. Leave music and routing alone. */
internal class JarvisVolume(
    host: FrameLayout,
    private val header: TextView?,
    val session: VoiceVolumeSession
) {
    private val context = host.context
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val stream = AudioManager.STREAM_VOICE_CALL
    private var previous = -1
    private var previousGain = 0
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
    private val label = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 18f
        gravity = Gravity.CENTER
    }
    private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        progressTintList = android.content.res.ColorStateList.valueOf(Color.rgb(67, 231, 160))
    }
    private val popup = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        background = GradientDrawable().apply {
            setColor(Color.rgb(21, 39, 55))
            setStroke(dp(1), Color.rgb(80, 135, 161))
            cornerRadius = dp(16).toFloat()
        }
        setPadding(dp(20), dp(7), dp(20), dp(7))
        gravity = Gravity.CENTER
        addView(label)
        addView(bar, LinearLayout.LayoutParams(-1, dp(18)))
        host.addView(this, FrameLayout.LayoutParams(dp(244), dp(JarvisLayout.headerHeight),
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(JarvisLayout.gap) })
    }
    private val hide = Runnable { popup.visibility = View.GONE }
    private val boost = ChatGptBoost(context, {
        popup.isAttachedToWindow && onSpeaker() &&
            audio.getStreamVolume(stream) == audio.getStreamMaxVolume(stream)
    }) { update(announce = true) }

    fun stopBoost() = boost.stop()

    @Suppress("DEPRECATION")
    private fun onSpeaker(): Boolean {
        if (audio.mode != AudioManager.MODE_IN_COMMUNICATION) return false
        return if (Build.VERSION.SDK_INT >= 31) {
            audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } else audio.isSpeakerphoneOn && !audio.isBluetoothScoOn && !audio.isWiredHeadsetOn
    }

    /** A null direction is a periodic read. A key press must show even at a limit. */
    fun update(elapsedMs: Long = 0, direction: Int? = null, announce: Boolean = false): Boolean {
        try {
            val speaker = onSpeaker()
            val max = audio.getStreamMaxVolume(stream)
            val atMax = max > 0 && audio.getStreamVolume(stream) == max
            if (!speaker || !atMax) stopBoost()
            if (max <= 0) return false
            val startupGain = session.takeStartupGainDb(elapsedMs, speaker, direction != null)
            if (startupGain != null) {
                session.rememberSpeaker(audio.getStreamVolume(stream))
                audio.setStreamVolume(stream, max, 0)
            } else if (direction != null) {
                if (!speaker) return false
                val db = VoiceTrack.step(boost.requested, direction == AudioManager.ADJUST_RAISE, atMax)
                if (db == null) {
                    stopBoost()
                    audio.adjustStreamVolume(stream, direction, 0)
                } else boost.select(db)
            } else boost.refresh()
            val level = audio.getStreamVolume(stream)
            if (startupGain != null) {
                MonitorLog.add(context, "VOICE_SPEAKER_VOLUME index=$level/$max")
                if (level == max) boost.select(startupGain)
            }
            if (level != previous || direction != null || startupGain != null || announce || previousGain != boost.applied) {
                val percent = (100f * level / max).roundToInt()
                header?.text = if (boost.applied > 0) "Голос +${boost.applied} дБ" else "Звук $percent%"
                label.text = boost.error ?: when {
                    boost.requested != boost.applied -> "Поиск голоса…"
                    boost.applied > 0 -> "ChatGPT  +${boost.applied} дБ"
                    else -> "Громкость $percent%"
                }
                bar.max = max
                bar.progress = level
                popup.visibility = View.VISIBLE
                popup.removeCallbacks(hide)
                popup.postDelayed(hide, 2000L)
                previous = level
                previousGain = boost.applied
            }
            return direction != null
        } catch (error: RuntimeException) {
            stopBoost()
            MonitorLog.add(context, "VOICE_VOLUME_FAILED ${error.javaClass.simpleName}")
            return false
        }
    }

    fun restore() {
        stopBoost()
        try {
            if (!onSpeaker()) return
            val target = session.restoreLevel(audio.getStreamVolume(stream)) ?: return
            audio.setStreamVolume(stream, target, 0)
            MonitorLog.add(context, "VOICE_SPEAKER_RESTORED index=${audio.getStreamVolume(stream)}")
        } catch (error: RuntimeException) {
            MonitorLog.add(context, "VOICE_RESTORE_FAILED ${error.javaClass.simpleName}")
        }
    }
}
