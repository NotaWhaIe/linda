package com.skycatslab.angelika

import android.content.Context

/** Prevent the still-authorized Accessibility service from restarting automation after Exit. */
internal object ExitControl {
    private const val PREFS = "angelika_chatgpt_exit"
    private const val KEY_STOPPED = "user_stopped"

    fun micPaused(context: Context) = BuildConfig.USB_VIDEO_TEST ||
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("mic_paused", false)

    fun setMicPaused(context: Context, paused: Boolean) {
        KernelWebcam.micPaused = paused
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("mic_paused", paused).commit()
    }

    fun isStopped(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_STOPPED, false)

    fun setStopped(context: Context, stopped: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_STOPPED, stopped).commit()
        if (stopped) Webcam.shutdownUsb()
    }
}
