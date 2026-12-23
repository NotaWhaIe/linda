package com.skycatslab.angelika

import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Main-thread owner. Only the focused idle clock may call poll(). */
internal class IdlePresence(private val activity: MainActivity) {
    var dark by mutableStateOf(false)
        private set
    private var camera: ClockCamera? = null
    private var light: ClockBacklight? = null
    private var policy = ClockPresence(0L)
    private var retryAt = 0L
    private var oldBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var oldUi = 0

    fun poll() {
        val now = SystemClock.elapsedRealtime()
        if (!MainActivity.canShowUsbPreview() || Webcam.active.value || Webcam.overlay.value ||
            Webcam.waiting.value || UsbDictation.active.value ||
            ChatGptBridge.voiceLaunchRequested(activity) || ChatGptBridge.backgroundSessionActive(activity)) {
            stop()
            return
        }
        if (camera != null || now < retryAt || ClockCamera.releasing) return
        policy = ClockPresence(now)
        camera = ClockCamera(activity.applicationContext,
            rotation = { activity.window.decorView.display?.rotation ?: 0 },
            onScore = { score ->
                policy.observe(SystemClock.elapsedRealtime(), score)
                shade(policy.dark)
                policy.sampleDelayMs
            },
            onFailure = {
                stop()
                retryAt = SystemClock.elapsedRealtime() + 15_000L
            }
        ).also { it.start() }
    }

    fun wake() {
        policy.touch(SystemClock.elapsedRealtime())
        shade(false)
    }

    fun stop() {
        camera?.close()
        camera = null
        shade(false)
    }

    @Suppress("DEPRECATION")
    private fun shade(value: Boolean) {
        if (value == dark) return
        dark = value
        val window = activity.window
        val decor = window.decorView
        val params = window.attributes
        if (value) {
            oldBrightness = params.screenBrightness
            oldUi = decor.systemUiVisibility
            params.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
            decor.systemUiVisibility = oldUi or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        } else {
            light?.close()
            light = null
            params.screenBrightness = oldBrightness
            decor.systemUiVisibility = oldUi
        }
        window.attributes = params
        if (value) light = ClockBacklight().also { it.start() }
        Log.i("LindaClock", if (value) "dim" else "restore")
    }
}
