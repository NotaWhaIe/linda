package com.skycatslab.angelika

import android.content.Context
import kotlin.math.roundToInt

internal class BrightnessScale(val maximum: Int, val minimum: Int = 1) {
    init { require(maximum >= 100 && minimum in 1..maximum) }

    fun raw(percent: Int) = (percent.coerceIn(0, 100) * maximum / 100f)
        .roundToInt().coerceIn(minimum, maximum)

    fun percent(value: Int, saved: Int): Int? = when {
        value !in 0..maximum -> null
        value == raw(saved) -> saved.coerceIn(0, 100)
        else -> (value * 100f / maximum).roundToInt()
    }

    companion object {
        fun of(context: Context): BrightnessScale {
            // Verified against DisplayPowerController on the Redmi 9C NFC running MIUI 12.
            if (android.os.Build.DEVICE == "angelican" && android.os.Build.VERSION.SDK_INT == 29)
                return BrightnessScale(2047, 15)
            val res = context.resources
            val max = runCatching {
                res.getInteger(res.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android"))
            }.getOrNull()?.takeIf { it in 255..65535 } ?: 255
            return BrightnessScale(max)
        }
    }
}
