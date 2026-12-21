package com.skycatslab.angelika

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // Starting a background microphone service at boot is supported on Android 9/10.
        // On later releases, the existing foreground Activity starts the microphone.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
        if (ExitControl.isStopped(context) || ExitControl.micPaused(context) || CassandraState.serviceActive.value ||
            !AccessibilityGate.isGranted(context) ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
        ) return

        // A ChatGPT conversation from before the reboot cannot still own the microphone.
        ChatGptBridge.confirmEnded(context, "DEVICE_REBOOT")
        ChatGptBridge.clearProbe(context)
        MonitorLog.add(context, "BOOT_LISTENING_REQUESTED")
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CassandraListeningService::class.java)
                    .setAction(CassandraListeningService.ACTION_START_AFTER_BOOT)
            )
        } catch (error: RuntimeException) {
            MonitorLog.add(context, "BOOT_LISTENING_START_FAILED type=${error.javaClass.simpleName}")
        }
    }
}
