package com.skycatslab.angelika

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.view.Gravity
import android.widget.Toast
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** MIUI 12 re-enables its USB chooser at BOOT_COMPLETED. Leave the USB notification intact. */
internal class UsbNotice : BroadcastReceiver() {
    companion object {
        private val applied = AtomicBoolean()
        private val supported get() = Build.DEVICE == "angelican" &&
            Build.VERSION.INCREMENTAL == "V12.0.14.0.QCSRUXM" && KernelWebcam.selected

        private fun quietChooser() {
            if (!supported || !applied.compareAndSet(false,true)) return
            thread(name="LindaUsbNotice") {
                val ok = runCatching {
                    val p = ProcessBuilder("su","-c",
                        "test \"$(getprop sys.boot_completed)\" = 1 || exit 1; " +
                        "dumpsys activity services com.android.settings | grep MiUsbService >/dev/null && exit 1; " +
                        "if test \"$(getprop miui.usb.dialog)\" = 1; then setprop miui.usb.dialog 0; fi; " +
                        "test \"$(getprop miui.usb.dialog)\" = 0").start()
                    try { p.waitFor(3, TimeUnit.SECONDS) && p.exitValue()==0 }
                    finally { p.destroy() }
                }.getOrDefault(false)
                if (!ok) applied.set(false)
            }
        }
    }

    private var registered=false
    private var configured=false
    private var notice: Toast?=null

    fun resume(activity: Activity) {
        if (!supported || registered) return
        if (!activity.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked)
            quietChooser()
        val filter=IntentFilter("android.hardware.usb.action.USB_STATE")
        val state=activity.registerReceiver(this,filter)
        configured=state?.getBooleanExtra("configured",false)==true
        registered=true
    }

    fun pause(activity: Activity) {
        if (registered) activity.unregisterReceiver(this)
        registered=false
        notice?.cancel()
    }

    override fun onReceive(context: Context, intent: Intent) {
        val ready=intent.getBooleanExtra("configured",false)
        if (registered && !configured && ready && !isInitialStickyBroadcast) {
            notice?.cancel()
            val label=if (Webcam.active.value && !intent.getBooleanExtra("adb",false))
                "USB · Веб-камера" else "USB · Подключено"
            notice=Toast.makeText(context,label,Toast.LENGTH_SHORT).apply {
                setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL,0,24)
                show()
            }
        }
        configured=ready
    }
}
