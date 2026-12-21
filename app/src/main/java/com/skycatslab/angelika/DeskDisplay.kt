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
            stats.mode?.let { append("    ·    Legion — ${it.title}") }
        }
        return label
    }
}

@Composable
internal fun DeskStrip(phoneModifier: Modifier, pcModifier: Modifier) {
    val context = LocalContext.current.applicationContext
    val lines by produceState("" to AnnotatedString(""), context) {
        val display = DeskLoadDisplay()
        while (true) {
            value = withContext(Dispatchers.IO) {
                val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -999) ?: -999
                val parts = mutableListOf<String>()
                if (level in 0..100) parts.add("АКБ $level%")
                if (temp != -999) parts.add(String.format(Locale.ROOT, "%.1f °C", temp / 10f))
                val load = display.update(DeskLink.read(context))
                parts.joinToString("    ·    ") to load
            }
            delay(5000)
        }
    }
    Text(lines.first, phoneModifier, color = Color(0xFF92C9D9), fontSize = 14.sp, maxLines = 1)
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
