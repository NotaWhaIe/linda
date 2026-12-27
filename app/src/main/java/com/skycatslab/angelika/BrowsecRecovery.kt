package com.skycatslab.angelika

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo

/** Gives Browsec's own retry time to work before using its Connect switch. */
internal class BrowsecRecovery(
    private val service: AccessibilityService,
    private val canOpen: () -> Boolean
) {
    private val handler = Handler(Looper.getMainLooper())
    private val network = service.getSystemService(ConnectivityManager::class.java)
    private val power = service.getSystemService(PowerManager::class.java)
    private val keyguard = service.getSystemService(KeyguardManager::class.java)
    private val reconnect = Runnable { openBrowsec() }
    private val checkScreen = Runnable { checkBrowsecScreen() }
    private var registered = false
    private var reconnectScheduled = false
    private var attempt: Attempt? = null

    private class Attempt(val deadline: Long, val openedApp: Boolean) {
        var dismissedPrompt = false
        var clickedConnect = false
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(net: Network, capabilities: NetworkCapabilities) {
            refresh()
        }

        override fun onLost(net: Network) {
            refresh()
        }
    }

    fun start() {
        if (registered || network == null) return
        try {
            network.registerDefaultNetworkCallback(callback, handler)
            registered = true
            refresh()
        } catch (error: RuntimeException) {
            MonitorLog.add(service, "BROWSEC_WATCH_FAILED type=${error.javaClass.simpleName}")
        }
    }

    fun stop() {
        if (registered) network?.unregisterNetworkCallback(callback)
        registered = false
        attempt = null
        reconnectScheduled = false
        handler.removeCallbacksAndMessages(null)
    }

    private fun capabilities(): NetworkCapabilities? =
        network?.getNetworkCapabilities(network.activeNetwork)

    private fun browsecIsAlwaysOn(): Boolean = try {
        Settings.Secure.getString(service.contentResolver, "always_on_vpn_app") == PACKAGE
    } catch (_: SecurityException) {
        false
    }

    private fun needsRecovery(capabilities: NetworkCapabilities?): Boolean =
        capabilities != null &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            browsecIsAlwaysOn()

    private fun refresh() {
        val capabilities = capabilities()
        if (needsRecovery(capabilities)) {
            scheduleReconnect(GRACE_MS)
            return
        }
        handler.removeCallbacks(reconnect)
        reconnectScheduled = false
        val vpnPresent = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        if (attempt != null && (!vpnPresent ||
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
        ) {
            finishAttempt(vpnPresent)
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (attempt != null || reconnectScheduled) return
        reconnectScheduled = true
        handler.postDelayed(reconnect, delayMs)
    }

    private fun openBrowsec() {
        reconnectScheduled = false
        if (!needsRecovery(capabilities())) return
        if (!canOpen() || power?.isInteractive != true || keyguard?.isKeyguardLocked == true) {
            scheduleReconnect(RETRY_MS)
            return
        }
        val foreground = service.rootInActiveWindow?.packageName?.toString()
        val openedApp = foreground != PACKAGE
        if (openedApp) {
            if (foreground != service.packageName || !MainActivity.canShowUsbPreview()) {
                scheduleReconnect(RETRY_MS)
                return
            }
            val intent = service.packageManager.getLaunchIntentForPackage(PACKAGE) ?: return
            try {
                service.startActivity(intent)
            } catch (error: ActivityNotFoundException) {
                MonitorLog.add(service, "BROWSEC_OPEN_FAILED type=${error.javaClass.simpleName}")
                scheduleReconnect(RETRY_MS)
                return
            }
        }
        attempt = Attempt(SystemClock.elapsedRealtime() + SCREEN_TIMEOUT_MS, openedApp)
        MonitorLog.add(service, "BROWSEC_RECONNECT_STARTED")
        handler.postDelayed(checkScreen, SCAN_MS)
    }

    private fun checkBrowsecScreen() {
        val current = attempt ?: return
        val capabilities = capabilities()
        val vpnPresent = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        if (vpnPresent && capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) {
            finishAttempt(true)
            return
        }
        if (!vpnPresent && !needsRecovery(capabilities)) {
            finishAttempt(false)
            return
        }
        if (SystemClock.elapsedRealtime() >= current.deadline) {
            finishAttempt(false)
            scheduleReconnect(RETRY_MS)
            return
        }
        val root = if (vpnPresent || current.clickedConnect) null else service.rootInActiveWindow
        if (root?.packageName?.toString() == PACKAGE) {
            val connect = root.findAccessibilityNodeInfosByViewId("$PACKAGE:id/onoff")
                .singleOrNull { it.isVisibleToUser && it.isEnabled && it.isCheckable }
            if (connect != null && !connect.isChecked) {
                current.clickedConnect = connect.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                MonitorLog.add(service, "BROWSEC_CONNECT_CLICK accepted=${current.clickedConnect}")
            } else if (connect == null && current.openedApp && !current.dismissedPrompt) {
                val warning = root.findAccessibilityNodeInfosByText(STOP_WARNING)
                if (warning.any { it.isVisibleToUser && it.text?.toString() == STOP_WARNING }) {
                    current.dismissedPrompt =
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                }
            }
        }
        handler.postDelayed(checkScreen, SCAN_MS)
    }

    private fun finishAttempt(connected: Boolean) {
        val current = attempt ?: return
        attempt = null
        handler.removeCallbacks(checkScreen)
        MonitorLog.add(service, "BROWSEC_RECONNECT_FINISHED connected=$connected")
        if (current.openedApp) restoreClock(0)
    }

    private fun restoreClock(scan: Int, requested: Boolean = false) {
        if (!registered || attempt != null || !canOpen() || power?.isInteractive != true ||
            keyguard?.isKeyguardLocked != false) return
        val foreground = service.rootInActiveWindow?.packageName?.toString()
        val action = clockReturnAction(foreground, service.packageName, scan, requested)
        when (action) {
            ClockReturn.STOP -> return
            ClockReturn.RESTORE -> MainActivity.restoreClockTask()
            ClockReturn.WAIT -> Unit
        }
        handler.postDelayed({ restoreClock(scan + 1, requested || action == ClockReturn.RESTORE) }, SCAN_MS)
    }

    private companion object {
        const val PACKAGE = "com.browsec.vpn"
        const val STOP_WARNING = "Приложение было остановлено менеджером задач"
        const val GRACE_MS = 15_000L
        const val RETRY_MS = 30_000L
        const val SCAN_MS = 500L
        const val SCREEN_TIMEOUT_MS = 12_000L
    }
}

internal enum class ClockReturn { WAIT, RESTORE, STOP }

// VPN validation can precede the first Browsec window. Never send Back to an unknown app.
internal fun clockReturnAction(foreground: String?, linda: String, scan: Int, requested: Boolean = false): ClockReturn = when {
    scan >= 6 -> ClockReturn.STOP
    foreground == "com.browsec.vpn" -> ClockReturn.RESTORE
    foreground == null || (foreground == linda && !requested && scan < 2) -> ClockReturn.WAIT
    else -> ClockReturn.STOP
}
