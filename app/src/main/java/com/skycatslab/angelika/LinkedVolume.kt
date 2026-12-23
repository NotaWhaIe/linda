package com.skycatslab.angelika

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

internal fun volumeIndex(index: Int, maximum: Int, targetMin: Int, targetMax: Int): Int {
    require(maximum > 0)
    return (index.toFloat() * targetMax / maximum).roundToInt().coerceIn(targetMin, targetMax)
}

internal fun speakerLabel(percent: Int, gain: Int): String {
    val jarvis = if (percent == 100 && (gain == 3 || gain == 6)) "+$gain дБ" else "$percent%"
    return "Звук $percent% (Джарвис $jarvis)"
}

internal data class SpeakerLevels(val media: Int, val voice: Int)

/** Keep the precise media index until VOICE actually moves. A round trip through
 * the coarser call scale would change the phone volume even with no key press. */
internal class SpeakerScale(val mediaMax: Int, val voiceMin: Int, val voiceMax: Int) {
    fun fromMedia(index: Int) = SpeakerLevels(index, volumeIndex(index, mediaMax, voiceMin, voiceMax))

    fun reconcile(previous: SpeakerLevels?, now: SpeakerLevels): SpeakerLevels = when {
        previous == null || previous.media != now.media -> fromMedia(now.media)
        previous.voice != now.voice -> SpeakerLevels(volumeIndex(now.voice, voiceMax, 0, mediaMax), now.voice)
        else -> now
    }

    fun step(level: SpeakerLevels, direction: Int, inCall: Boolean): SpeakerLevels {
        require(direction == -1 || direction == 1)
        if (!inCall) return fromMedia((level.media + direction).coerceIn(0, mediaMax))
        val next = (level.voice + direction).coerceIn(voiceMin, voiceMax)
        if (next != level.voice) return SpeakerLevels(volumeIndex(next, voiceMax, 0, mediaMax), next)
        // Android may forbid zero on calls. Keep the requested media zero after exit.
        return if (direction < 0) fromMedia(0) else fromMedia(mediaMax)
    }

    fun atMax(level: SpeakerLevels) = level.media == mediaMax && level.voice == voiceMax
}

/** A stored boost is a confirmed choice. Never persist an outstanding track search. */
internal fun retainedGain(saved: Int, atMax: Boolean, confirmed: Int? = null): Int {
    val db = confirmed ?: saved
    return if (atMax && (db == 3 || db == 6)) db else 0
}

/** Only for Accessibility, which can consume DOWN before Android generates repeats. */
internal class VolumeHold {
    var direction = 0
        private set
    private var remaining = 0

    fun start(step: Int, limit: Int) {
        direction = step
        remaining = limit
    }

    fun release(step: Int): Boolean {
        if (direction != step) return false
        cancel()
        return true
    }

    fun cancel() {
        direction = 0
        remaining = 0
    }

    fun repeatStep(): Int? {
        if (remaining <= 0) return null
        remaining--
        return direction
    }
}

internal fun idleAudioMode(mode: Int, ownsDuplex: Boolean, speaker: Boolean) =
    mode == AudioManager.MODE_NORMAL || (mode == AudioManager.MODE_IN_COMMUNICATION && ownsDuplex && speaker)

internal class LinkedVolume(private val audio: AudioManager, context: Context) {
    private val saved = context.getSharedPreferences("jarvis_volume", Context.MODE_PRIVATE)
    private val media = AudioManager.STREAM_MUSIC
    private val voice = AudioManager.STREAM_VOICE_CALL
    val scale = SpeakerScale(audio.getStreamMaxVolume(media), audio.getStreamMinVolume(voice),
        audio.getStreamMaxVolume(voice))
    val percent: Int get() = volumeIndex(audio.getStreamVolume(media), scale.mediaMax, 0, 100)
    val gain: Int get() = retainedGain(saved.getInt("gain", 0), true)

    fun rememberGain(db: Int) {
        val value = retainedGain(gain, db != 0 && scale.atMax(read()), db)
        if (value != gain) {
            saved.edit().putInt("gain", value).apply()
            revision.intValue++
        }
    }

    fun read() = SpeakerLevels(audio.getStreamVolume(media), audio.getStreamVolume(voice))

    fun applyLevels(before: SpeakerLevels, target: SpeakerLevels, showUi: Boolean = false): SpeakerLevels {
        if (before.media < scale.mediaMax || target.media < scale.mediaMax) rememberGain(0)
        if (before.media != target.media || showUi) {
            audio.setStreamVolume(media, target.media, if (showUi) AudioManager.FLAG_SHOW_UI else 0)
        }
        // A system cap on MEDIA must also cap the requested call volume.
        val actual = audio.getStreamVolume(media)
        val wanted = if (actual == target.media) target.voice else scale.fromMedia(actual).voice
        if (audio.getStreamVolume(voice) != wanted) audio.setStreamVolume(voice, wanted, 0)
        val result = read()
        if (result.media < scale.mediaMax) rememberGain(0)
        if (result != before) revision.intValue++
        return result
    }

    @Suppress("DEPRECATION")
    fun externalOutput() = audio.isBluetoothA2dpOn || audio.isBluetoothScoOn || audio.isWiredHeadsetOn ||
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { externalType(it.type) }

    @Suppress("DEPRECATION")
    fun phoneSpeaker(): Boolean {
        val mode = audio.mode
        val local = mode == AudioManager.MODE_IN_COMMUNICATION && Webcam.service?.ownsWakeDuplex() == true
        return idleAudioMode(mode, local, audio.isSpeakerphoneOn) && !audio.isVolumeFixed && !externalOutput()
    }

    fun idleKey(direction: Int): Boolean {
        if (!phoneSpeaker()) return false
        val before = read()
        applyLevels(before, scale.step(before, direction, inCall = false), showUi = true)
        return true
    }

    fun observePhone() {
        if (phoneSpeaker() && audio.getStreamVolume(media) < scale.mediaMax) rememberGain(0)
    }

    companion object {
        val revision = mutableIntStateOf(0)

        fun externalType(type: Int) = when (type) {
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> true
            else -> false
        }

        // MIUI also changes volume from its slider. Never trust a broadcast value.
        fun observe(context: Context, refresh: () -> Unit): BroadcastReceiver {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    refresh()
                }
            }
            ContextCompat.registerReceiver(context, receiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            return receiver
        }
    }
}
