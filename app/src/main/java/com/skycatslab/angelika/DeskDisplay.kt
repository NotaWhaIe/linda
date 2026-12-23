package com.skycatslab.angelika

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

internal class DeskLoadDisplay {
    private var previous: DeskLink.Stats? = null
    private var label = AnnotatedString("")

    fun update(stats: DeskLink.Stats?): AnnotatedString {
        val last = previous
        if (stats != null && stats.nonce == last?.nonce) return label
        previous = stats
        label = buildAnnotatedString {
            if (stats == null) return@buildAnnotatedString
            fun metric(name: String, value: Int, prior: Int?) {
                if (length > 0) append("   ")
                val color = when (minOf(value, prior ?: 0)) {
                    in 90..100 -> Color(0xFFFF6464)
                    in 75..89 -> Color(0xFFFFC247)
                    else -> Color.Unspecified
                }
                withStyle(SpanStyle(color = color)) { append("$name $value%") }
            }
            fun temperature(value: Int?, warn: Int, hot: Int) {
                if (value == null) return
                val color = when {
                    value >= hot -> Color(0xFFFF6464)
                    value >= warn -> Color(0xFFFFC247)
                    else -> Color.Unspecified
                }
                withStyle(SpanStyle(color = color)) { append("  $value °C") }
            }
            metric("CPU", stats.cpu, last?.cpu)
            temperature(stats.cpuTemp, 85, 95)
            stats.gpu?.let { metric("GPU", it, last?.gpu) }
            if (stats.gpu != null) temperature(stats.gpuTemp, 80, 87)
            metric("RAM", stats.ram, last?.ram)
            stats.mode?.let { append("    ·    ${it.title}") }
        }
        return label
    }
}

/** ACC can pause charging while USB stays online. Use the battery's net current
 * when available. The small dead band ignores fluctuations around zero. */
internal fun batteryMode(plugged: Int, status: Int, microamps: Int?, controller: Int? = null): String {
    if (plugged == 0) return "От АКБ"
    // A real zero from the controller is distinct from a missing Android reading.
    val current = controller ?: microamps.takeUnless { it == Int.MIN_VALUE || it == 0 }
    if (plugged > 0 && current != null) {
        return when {
            current > 20_000 -> "Заряжается"
            current < -20_000 -> "Разряжается"
            else -> "Питается от сети"
        }
    }
    return when (status) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "Заряжается"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "Разряжается"
        BatteryManager.BATTERY_STATUS_FULL -> "Заряжена"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Не заряжается"
        else -> "АКБ"
    }
}

private suspend fun Context.batteryLabel(sensor: ClockBatteryCurrent): String {
    val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
    val measured = sensor.read(plugged)
    if (battery == null) return ""
    val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val temp = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -999)
    val parts = mutableListOf<String>()
    if (level in 0..100) {
        val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val androidCurrent = if (measured != null) null else runCatching {
            getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        }.getOrNull()
        parts.add("${batteryMode(plugged, status, androidCurrent, measured)} $level%")
    }
    if (temp != -999) parts.add(String.format(Locale.ROOT, "%.1f °C", temp / 10f))
    return parts.joinToString("    ·    ")
}

@Composable
internal fun DeskStrip(phoneModifier: Modifier, pcModifier: Modifier) {
    val context = LocalContext.current.applicationContext
    val lines by produceState("" to AnnotatedString(""), context) {
        val display = DeskLoadDisplay()
        withContext(Dispatchers.IO) {
            ClockBatteryCurrent().use { sensor ->
                while (true) {
                    value = context.batteryLabel(sensor) to display.update(DeskLink.read(context))
                    delay(5000)
                }
            }
        }
    }
    val volume = remember(context) { LinkedVolume(context.getSystemService(android.media.AudioManager::class.java), context) }
    val sound by produceState("", volume, LinkedVolume.revision.intValue) {
        while (true) {
            val percent = volume.percent
            value = speakerLabel(percent, volume.gain)
            delay(1500L)
        }
    }
    val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
    Text(lines.first + "    ·    " + sound, phoneModifier, color = Color(0xFF92C9D9),
        fontSize = (14f / fontScale).sp, maxLines = 1, softWrap = false)
    Text(lines.second, pcModifier, color = Color(0xFF92C9D9), fontSize = 14.sp, maxLines = 1)
}

@Composable
internal fun ProximityWake(onNear: () -> Unit) {
    val context = LocalContext.current
    val action by rememberUpdatedState(onNear)
    DisposableEffect(context) {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val proximity = manager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        val listener = object : SensorEventListener {
            private var far = false
            override fun onSensorChanged(event: SensorEvent) {
                val near = event.values[0] < minOf(5f, event.sensor.maximumRange)
                if (far && near) action()
                far = !near
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (proximity != null) manager.registerListener(listener, proximity, SensorManager.SENSOR_DELAY_NORMAL)
        onDispose { manager.unregisterListener(listener) }
    }
}
