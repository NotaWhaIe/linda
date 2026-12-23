package com.skycatslab.angelika

import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import java.util.Calendar

/**
 * Logical levels are 0..100. Android volume indices are usually much coarser;
 * store the exact requested logical percent, and log the actual stream index.
 * Voice confirmations are played BEFORE executing a setting change.
 */
internal class AssistantDeviceLevels(private val context: Context) {
    enum class Kind { VOLUME, BRIGHTNESS }
    data class Change(
        val kind: Kind, val percent: Int, val isDay: Boolean
    )

    private val audio: AudioManager
        get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun isDayNow(settings: AssistantClockSettings = AssistantClockSettingsStore.load(context)): Boolean {
        val calendar = Calendar.getInstance()
        return settings.isDayAt(calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE))
    }

    fun plan(action: AssistantVoiceCommandParser.Action, explicit: Int?): Change? {
        val settings = AssistantClockSettingsStore.load(context)
        val day = isDayNow(settings)
        val kind = when (action) {
            AssistantVoiceCommandParser.Action.VOLUME_UP,
            AssistantVoiceCommandParser.Action.VOLUME_DOWN,
            AssistantVoiceCommandParser.Action.VOLUME_SET -> Kind.VOLUME
            AssistantVoiceCommandParser.Action.BRIGHTNESS_UP,
            AssistantVoiceCommandParser.Action.BRIGHTNESS_DOWN,
            AssistantVoiceCommandParser.Action.BRIGHTNESS_SET -> Kind.BRIGHTNESS
            else -> return null
        }
        if (kind == Kind.VOLUME) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val index = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val target = when (action) {
                AssistantVoiceCommandParser.Action.VOLUME_UP -> relativeVolume(index, max, true)
                AssistantVoiceCommandParser.Action.VOLUME_DOWN -> relativeVolume(index, max, false)
                else -> explicit?.coerceIn(0, 100) ?: return null
            }
            return Change(kind, target, day)
        }
        val current = if (day) settings.dayBrightnessPercent else settings.nightBrightnessPercent
        val target = when (action) {
            AssistantVoiceCommandParser.Action.BRIGHTNESS_UP -> nextHigherMultipleOfFive(current)
            AssistantVoiceCommandParser.Action.BRIGHTNESS_DOWN -> nextLowerMultipleOfFive(current)
            else -> explicit?.coerceIn(0, 100) ?: return null
        }
        return Change(kind, target, day)
    }

    fun canSetBrightness(): Boolean = Settings.System.canWrite(context)

    fun apply(change: Change): Boolean {
        val settings = AssistantClockSettingsStore.load(context)
        val success = if (change.kind == Kind.VOLUME) {
            applyAudioVolume(change.percent)
        } else {
            applyScreenBrightness(change.percent)
        }
        if (!success) return false
        val revised = when (change.kind) {
            Kind.VOLUME -> if (change.isDay) settings.copy(
                dayVolumePercent = change.percent, dayMediaVolumePercent = change.percent
            ) else settings.copy(
                nightVolumePercent = change.percent, nightMediaVolumePercent = change.percent
            )
            Kind.BRIGHTNESS -> if (change.isDay) settings.copy(dayBrightnessPercent = change.percent)
                else settings.copy(nightBrightnessPercent = change.percent)
        }
        val saved = AssistantClockSettingsStore.save(context, revised)
        MonitorLog.add(context, "DEVICE_LEVEL_SAVED kind=${change.kind} " +
            "period=${if (change.isDay) "day" else "night"} requested=${change.percent} saved=$saved")
        return saved
    }

    private fun applyAudioVolume(percent: Int): Boolean = try {
        val linked = LinkedVolume(audio, context)
        if (!linked.phoneSpeaker() || ChatGptBridge.backgroundSessionActive(context) ||
            ChatGptBridge.voiceLaunchRequested(context)) false
        else {
            val target = linked.scale.fromMedia(volumeIndex(percent, 100, 0, linked.scale.mediaMax))
            val actual = linked.applyLevels(linked.read(), target)
            MonitorLog.add(context, "DEVICE_VOLUME_APPLIED requested=$percent actual=$actual target=$target")
            actual == target
        }
    } catch (e: Exception) {
        MonitorLog.add(context, "DEVICE_VOLUME_FAILED ${e.javaClass.simpleName}")
        false
    }

    private fun applyScreenBrightness(percent: Int): Boolean {
        if (!canSetBrightness()) {
            MonitorLog.add(context, "DEVICE_BRIGHTNESS_NO_WRITE_SETTINGS requested=$percent")
            return false
        }
        return try {
            val resolver = context.contentResolver
            val originalMode = Settings.System.getInt(resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val target = BrightnessScale.of(context).raw(percent)
            val manual = Settings.System.putInt(resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val applied = manual && Settings.System.putInt(resolver,
                Settings.System.SCREEN_BRIGHTNESS, target)
            if (!applied) Settings.System.putInt(resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE, originalMode)
            val observed = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            MonitorLog.add(context, "DEVICE_BRIGHTNESS_APPLIED requested=$percent " +
                "rawTarget=$target rawObserved=$observed originalMode=$originalMode applied=$applied")
            applied && observed == target
        } catch (e: Exception) {
            MonitorLog.add(context, "DEVICE_BRIGHTNESS_FAILED ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /** Starting a service or saving unrelated settings must preserve the phone level. */
    fun applySavedProfile(day: Boolean, applyVolume: Boolean) {
        val settings = AssistantClockSettingsStore.load(context)
        val volume = settings.volumeFor(day)?.takeIf { applyVolume }
        val applied = volume != null && applyAudioVolume(volume)
        val brightness = if (day) settings.dayBrightnessPercent else settings.nightBrightnessPercent
        if (canSetBrightness()) applyScreenBrightness(brightness)
        else MonitorLog.add(context, "DEVICE_BRIGHTNESS_PROFILE_SKIPPED_NO_PERMISSION")
        MonitorLog.add(context, "DEVICE_PROFILE_APPLIED period=${if (day) "day" else "night"} " +
            "volume=${if (applied) volume else "unchanged"} brightness=$brightness")
    }

    companion object {
        fun shouldApplyVolume(previousDay: Boolean?, day: Boolean, edited: Boolean) =
            edited || (previousDay != null && previousDay != day)

        /** Skip a percentage that Android rounds back to the same hardware index. */
        fun relativeVolume(index: Int, maximum: Int, up: Boolean): Int {
            val current = volumeIndex(index, maximum, 0, 100)
            val next = if (up) nextHigherMultipleOfFive(current) else nextLowerMultipleOfFive(current)
            if (volumeIndex(next, 100, 0, maximum) != index) return next
            return volumeIndex(index + if (up) 1 else -1, maximum, 0, 100)
        }

        /** 68 -> 70; 70 -> 75; 99 -> 100; 100 -> 100. */
        fun nextHigherMultipleOfFive(current: Int): Int =
            (((current.coerceIn(0, 100) / 5) + 1) * 5).coerceAtMost(100)
        /** 68 -> 65; 70 -> 65; 0 -> 0. */
        fun nextLowerMultipleOfFive(current: Int): Int =
            (((current.coerceIn(0, 100) - 1).coerceAtLeast(0) / 5) * 5).coerceAtLeast(0)
    }
}
