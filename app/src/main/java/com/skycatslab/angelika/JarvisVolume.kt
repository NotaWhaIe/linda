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

/** The same session survives Accessibility rebinds. A route change must never
 * copy a headset index to the speaker or re-arm boost on disconnect. */
internal class VoiceVolumeSession {
    private var pending = true
    private var speakerLinked = false
    private var rebound = false

    fun rebind() { rebound = speakerLinked }

    fun externalOutput() {
        speakerLinked = false
        pending = false
        rebound = false
    }

    fun takeStartupGainDb(elapsedMs: Long, speaker: Boolean, manual: Boolean, saved: Int): Int? {
        if (manual || elapsedMs !in 0L..5000L) pending = false
        if (!speaker) {
            rebound = false
            speakerLinked = false
            return null
        }
        val restore = pending || rebound
        rebound = false
        pending = false
        speakerLinked = true
        return if (!manual && restore) retainedGain(saved, true) else null
    }
}

/** ChatGPT uses USAGE_VOICE_COMMUNICATION on the Redmi. Never change routing. */
internal class JarvisVolume(
    host: FrameLayout,
    private val header: TextView?,
    val session: VoiceVolumeSession,
    private val active: () -> Boolean
) {
    private val context = host.context
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val linkedVolume = LinkedVolume(audio, context)
    private val scale = linkedVolume.scale
    private var previous: SpeakerLevels? = null
    private var lastDisplay: SpeakerLevels? = null
    private var lastSpeaker = false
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
    // ChatGPT can hold key focus during a USB call. Keep the same volume steps
    // available on the non-focusable overlay. Only these buttons can raise gain.
    private fun volumeKey(symbol: String, description: String, direction: Int) = TextView(context).apply {
        text = symbol
        contentDescription = description
        gravity = Gravity.CENTER
        textSize = 26f
        setTextColor(Color.WHITE)
        setOnClickListener { ChatGptUiMonitor.adjustVoiceVolume(direction) }
    }
    private val quieter = volumeKey("−", "Убавить громкость", AudioManager.ADJUST_LOWER)
    private val louder = volumeKey("+", "Прибавить громкость", AudioManager.ADJUST_RAISE)
    private val popup = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        background = GradientDrawable().apply {
            setColor(Color.rgb(21, 39, 55))
            setStroke(dp(1), Color.rgb(80, 135, 161))
            cornerRadius = dp(16).toFloat()
        }
        gravity = Gravity.CENTER
        addView(quieter, LinearLayout.LayoutParams(dp(48), -1))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(label)
            addView(bar, LinearLayout.LayoutParams(-1, dp(18)))
        }, LinearLayout.LayoutParams(0, -1, 1f))
        addView(louder, LinearLayout.LayoutParams(dp(48), -1))
        host.addView(this, FrameLayout.LayoutParams(dp(300), dp(JarvisLayout.headerHeight),
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(JarvisLayout.gap) })
    }
    private val hide = Runnable { popup.visibility = View.GONE }
    private val boost = ChatGptBoost(context, {
        active() && popup.isAttachedToWindow && onSpeaker() && scale.atMax(linkedVolume.read())
    }) {
        if (active()) update(announce = true)
    }

    fun stopBoost() = boost.stop()

    val repeatLimit get() = scale.voiceMax

    fun externalOutput() {
        session.externalOutput()
        previous = null
        stopBoost()
    }

    @Suppress("DEPRECATION")
    fun onSpeaker(): Boolean {
        if (audio.mode != AudioManager.MODE_IN_COMMUNICATION || audio.isVolumeFixed ||
            linkedVolume.externalOutput()) return false
        return if (Build.VERSION.SDK_INT >= 31) {
            audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } else audio.isSpeakerphoneOn
    }

    private fun speakerVolume(elapsedMs: Long, direction: Int?, physical: Boolean): SpeakerLevels {
        val before = linkedVolume.read()
        val startup = if (previous == null) session.takeStartupGainDb(elapsedMs, speaker = true,
            manual = direction != null, saved = linkedVolume.gain) else null
        val aligned = scale.reconcile(previous, before)
        val atMax = scale.atMax(aligned)
        if (!atMax || !scale.atMax(before)) stopBoost()
        val gainStep = if (direction == null || physical) null
            else VoiceTrack.step(boost.requested, direction > 0, atMax)
        val target = if (direction != null && gainStep == null) {
            scale.step(aligned, direction, inCall = true)
        } else aligned
        if (!scale.atMax(target)) stopBoost()
        val now = if (target != before) linkedVolume.applyLevels(before, target) else before
        previous = now
        if (!scale.atMax(now)) {
            stopBoost()
            linkedVolume.rememberGain(0)
        } else {
            when {
                gainStep != null -> {
                    if (gainStep < linkedVolume.gain) linkedVolume.rememberGain(0)
                    boost.select(gainStep)
                }
                startup != null -> boost.select(startup)
                else -> boost.refresh()
            }
            if (boost.applied > 0 && boost.applied == boost.requested)
                linkedVolume.rememberGain(boost.applied)
        }
        if (startup != null) MonitorLog.add(context,
            "VOICE_SPEAKER_VOLUME index=${now.voice}/${scale.voiceMax} media=${now.media}/${scale.mediaMax}")
        return now
    }

    /** All key presses update both indices and the display in the same main-thread turn. */
    fun update(elapsedMs: Long = 0, direction: Int? = null, announce: Boolean = false,
               physical: Boolean = false): Boolean {
        try {
            val speaker = onSpeaker()
            quieter.visibility = if (speaker) View.VISIBLE else View.INVISIBLE
            louder.visibility = quieter.visibility
            val level = if (speaker) speakerVolume(elapsedMs, direction, physical) else {
                stopBoost()
                previous = null
                if (linkedVolume.externalOutput()) session.externalOutput()
                else session.takeStartupGainDb(elapsedMs, false, direction != null, 0)
                if (direction != null) return false
                linkedVolume.read()
            }

            if (level != lastDisplay || speaker != lastSpeaker || direction != null || announce ||
                previousGain != boost.applied) {
                val percent = if (speaker) volumeIndex(level.media, scale.mediaMax, 0, 100)
                    else volumeIndex(level.voice, scale.voiceMax, 0, 100)
                header?.text = if (boost.applied > 0) "Голос +${boost.applied} дБ" else "Звук $percent%"
                label.text = boost.error ?: when {
                    boost.requested != boost.applied -> "Поиск голоса…"
                    boost.applied > 0 -> "ChatGPT  +${boost.applied} дБ"
                    else -> "Громкость $percent%"
                }
                bar.max = 100
                bar.progress = percent
                popup.visibility = View.VISIBLE
                popup.removeCallbacks(hide)
                popup.postDelayed(hide, 2000L)
                lastDisplay = level
                lastSpeaker = speaker
                previousGain = boost.applied
            }
            return direction != null
        } catch (error: RuntimeException) {
            stopBoost()
            MonitorLog.add(context, "VOICE_VOLUME_FAILED ${error.javaClass.simpleName}")
            // Do not hand a key back to Android if one of the two writes already succeeded.
            return direction != null && previous != null
        }
    }
}
