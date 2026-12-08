package com.skycatslab.angelika

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/** Check whether our Accessibility service is enabled by the user. */
object AccessibilityGate {
    fun isGranted(context: Context): Boolean {
        val component = ComponentName(context, ChatGptUiMonitor::class.java)
        // Android can temporarily unbind an enabled service without changing this setting.
        return Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )?.split(':')?.any { ComponentName.unflattenFromString(it) == component } == true
    }

    fun isConnected(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
            as? AccessibilityManager ?: return false
        return manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any { info ->
            val component = info.resolveInfo.serviceInfo
            component.packageName == context.packageName &&
                component.name == ChatGptUiMonitor::class.java.name
        }
    }
}
