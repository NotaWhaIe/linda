package com.skycatslab.angelika

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.SystemClock
import kotlin.concurrent.thread

/** One non-persistent request. A stale preference must never click End after a rebind. */
internal class UsbVoiceTransfer(val key: Pair<Long, Int>, val call: Long, val window: Int) {
    var clicked = false
        private set
    private var returned = false
    var uncertain = false
        private set
    private var manualCheck = false

    fun requireManualCheck() {
        uncertain = true
        manualCheck = false
    }

    fun beginManualCheck(active: Long, windowId: Int): Boolean {
        if (!uncertain || manualCheck || returned || active != call || windowId != window) return false
        manualCheck = true
        return true
    }

    val verifying get() = if (uncertain) manualCheck else clicked

    fun claimReturn(verified: Boolean, resumedAndFocused: Boolean): Boolean {
        if (returned || !verifying || !verified || !resumedAndFocused) return false
        returned = true
        return true
    }

    fun claimClick(current: Pair<Long, Int>?, active: Long, windowId: Int, visiblePair: Boolean): Boolean {
        if (clicked || uncertain || !visiblePair || window < 0 || call <= 0 || key.second <= 0 ||
            key != current || active != call || window != windowId) return false
        clicked = true
        return true
    }

    // A project header may itself contain a control named End.
    fun finished(startVisible: Boolean, hasMic: Boolean, complete: Boolean,
                 endLabel: Boolean, projectHeader: Boolean, recording: Boolean?,
                 localReleased: Boolean) =
        verifying && startVisible && !hasMic && complete && (!endLabel || projectHeader) &&
            recording == false && localReleased
}

internal fun matchingVoiceTrack(first: Int?, fresh: Int?, ageMs: Long) =
    first != null && first > 0 && first == fresh && ageMs in 0..400

/** Best effort only. Never change a stream volume, audio focus or session zero.
 * The worker owns the effect throughout, including cancellation during construction. */
internal class VoiceAttenuation(private val context: Context) {
    @Volatile private var closed = false
    private val cancelled = java.util.concurrent.CountDownLatch(1)

    @Suppress("DEPRECATION")
    private fun speaker() = context.getSystemService(AudioManager::class.java).run {
        mode == AudioManager.MODE_IN_COMMUNICATION && isSpeakerphoneOn && !isBluetoothScoOn && !isWiredHeadsetOn
    }

    fun start() {
        val started = SystemClock.elapsedRealtime()
        thread(name = "LindaVoiceAttenuation", isDaemon = true) {
            var effect: DynamicsProcessing? = null
            var enabledHere = false
            try {
                if (closed || !speaker()) return@thread
                val track = VoiceTrack.current(context) ?: return@thread
                if (closed || track <= 0 || SystemClock.elapsedRealtime() - started > 400) return@thread
                val fx = DynamicsProcessing(track)
                effect = fx
                if (closed || !fx.hasControl() || fx.enabled) return@thread
                val current = VoiceTrack.current(context)
                if (!matchingVoiceTrack(track, current, SystemClock.elapsedRealtime() - started)) return@thread
                if (closed || !fx.hasControl() || fx.enabled) return@thread
                fx.setInputGainAllChannelsTo(-96f)
                check(fx.channelCount > 0 && (0 until fx.channelCount).all {
                    fx.getInputGainByChannelIndex(it) <= -90f
                })
                if (closed || !fx.hasControl() || !speaker() || SystemClock.elapsedRealtime() - started > 400) return@thread
                enabledHere = true
                fx.enabled = true
                check(fx.enabled)
                MonitorLog.add(context, "USB_VOICE_ATTENUATION_ENABLED ms=${SystemClock.elapsedRealtime() - started}")
                while (!closed && fx.hasControl() && SystemClock.elapsedRealtime() - started < 8000 &&
                    !cancelled.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (!speaker() || VoiceTrack.current(context) != track) break
                }
            } catch (e: Exception) {
                MonitorLog.add(context, "USB_VOICE_ATTENUATION_FAILED type=${e.javaClass.simpleName}")
            } finally {
                effect?.let { fx ->
                    runCatching { if (enabledHere && fx.hasControl()) fx.enabled = false }
                    runCatching { fx.release() }
                }
            }
        }
    }

    fun close() {
        closed = true
        cancelled.countDown()
    }
}
