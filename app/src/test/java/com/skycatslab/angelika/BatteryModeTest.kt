package com.skycatslab.angelika

import android.os.BatteryManager
import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryModeTest {
    @Test fun usedMemoryCountsAvailableBytesAndRejectsBadReadings() {
        assertEquals("0%", usedPercent(100, 100))
        assertEquals("100%", usedPercent(100, 0))
        assertEquals("7%", usedPercent(110L shl 30, 102L shl 30))
        assertEquals("47%", usedPercent(3872200L * 1024, 2038708L * 1024))
        assertEquals("—", usedPercent(0, 0))
        assertEquals("—", usedPercent(100, 101))
        assertEquals("—", usedPercent(100, -1))
    }

    private val usb = BatteryManager.BATTERY_PLUGGED_USB

    @Test fun redmiChargesAndDischargesWithCableConnected() {
        assertEquals("Заряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_CHARGING, 724200))
        assertEquals("Разряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_DISCHARGING, -537500))
        assertEquals("Разряжается", batteryMode(usb, BatteryManager.BATTERY_STATUS_CHARGING, -492800))
    }

    @Test fun pluggedInAndNearlyZeroNetCurrent() {
        for (current in listOf(-20000, 0, 1300, 20000))
            assertEquals("От сети", batteryMode(usb, BatteryManager.BATTERY_STATUS_NOT_CHARGING, 0, current))
        assertEquals("От сети", batteryMode(usb, BatteryManager.BATTERY_STATUS_DISCHARGING, -1500))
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
        assertEquals("От сети", batteryMode(usb, paused, -240000, 0))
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
