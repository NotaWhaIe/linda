package com.skycatslab.angelika

import android.os.BatteryManager
import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryModeTest {
    private val usb = BatteryManager.BATTERY_PLUGGED_USB

    @Test fun redmiChargesAndDischargesWithCableConnected() {
        assertEquals("Заряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_CHARGING, 724200))
        assertEquals("Разряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_DISCHARGING, -537500))
        assertEquals("Разряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_CHARGING, -492800))
    }

    @Test fun pluggedInAndNearlyZeroNetCurrent() {
        for (current in listOf(-20000, 0, 1300, 20000))
            assertEquals("Питается от сети", batteryMode(usb, BatteryManager.BATTERY_STATUS_NOT_CHARGING, 0, current))
        assertEquals("Питается от сети", batteryMode(usb, BatteryManager.BATTERY_STATUS_DISCHARGING, -1500))
    }

    @Test fun noCableOrNoCurrentSensor() {
        assertEquals("От АКБ", batteryMode(0, BatteryManager.BATTERY_STATUS_DISCHARGING, -500000))
        assertEquals("Заряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_CHARGING, Int.MIN_VALUE))
        assertEquals("Заряжена", batteryMode(usb, BatteryManager.BATTERY_STATUS_FULL, Int.MIN_VALUE))
        assertEquals("АКБ", batteryMode(-1, BatteryManager.BATTERY_STATUS_UNKNOWN, Int.MIN_VALUE))
    }

    @Test fun redmiControllerOverridesZeroOrStaleAndroidData() {
        val paused = BatteryManager.BATTERY_STATUS_NOT_CHARGING
        assertEquals("Разряжается", batteryMode(usb, paused, 0, -547800))
        assertEquals("Разряжается", batteryMode(usb, paused, 0, -20001))
        assertEquals("Заряжается", batteryMode(usb, paused, 0, 20001))
        assertEquals("Заряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_DISCHARGING, -240000, 742400))
        assertEquals("Питается от сети", batteryMode(usb, paused, -240000, 0))
        assertEquals("От АКБ", batteryMode(0, paused, 0, 742400))
    }

    @Test fun androidZeroAloneDoesNotProveExternalPower() {
        for (missing in listOf(0, Int.MIN_VALUE)) {
            assertEquals("Не заряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_NOT_CHARGING, missing))
            assertEquals("Заряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_CHARGING, missing))
            assertEquals("Разряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_DISCHARGING, missing))
        }
    }
}
