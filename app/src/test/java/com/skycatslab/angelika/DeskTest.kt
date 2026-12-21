package com.skycatslab.angelika

import androidx.compose.ui.graphics.Color
import org.junit.Assert.*
import org.junit.Test

class DeskTest {
    @Test fun webcamRequiresAnExplicitAddressedCommand() {
        fun command(text: String) = AssistantVoiceCommandParser.deskRequest(text, "Джарвис")
        assertEquals(DeskLink.Request.CAMERA_ON, command("Джарвис, включи веб-камеру"))
        assertEquals(DeskLink.Request.CAMERA_OFF, command("Джарвис выключи вебкамеру"))
        assertTrue(AssistantVoiceCommandParser.isAllowedAddressedSpeech("Джарвис включи веб камеру", "Джарвис"))
        assertNull(command("включи веб-камеру"))
        assertNull(command("Джарвис, не включи веб камеру"))
        assertNull(command("Джарвис включи веб камеру потом"))
    }

    @Test fun displayScale() {
        val screen = BrightnessScale(2047, 15)
        assertEquals(2047, screen.raw(100))
        assertEquals(1024, screen.raw(50))
        assertEquals(15, screen.raw(-1))
        assertEquals(100, screen.percent(2047, 15))
        assertEquals(50, screen.percent(1024, 100))
        assertNull(screen.percent(-1, 0))
        assertEquals(128, BrightnessScale(255).raw(50))
        for (i in 0..100) assertEquals(i, screen.percent(screen.raw(i), i))
    }

    @Test fun onlyExactAddressedCommands() {
        fun command(text: String) = AssistantVoiceCommandParser.deskRequest(text, "Джарвис")
        assertEquals(DeskLink.Request.CALC, command("Джарвис, открой калькулятор на компьютере"))
        assertEquals(DeskLink.Request.NOTEPAD, command("Джарвис, запусти блокнот на компьютере"))
        assertEquals(DeskLink.Request.STATUS, command("Джарвис, статус компьютера"))
        assertTrue(AssistantVoiceCommandParser.isAllowedAddressedSpeech("Джарвис, статус компьютера", "Джарвис"))
        assertNull(command("Линда, статус компьютера"))
        assertNull(command("Джарвис, не открывай калькулятор на компьютере"))
        assertNull(command("Джарвис, запусти блокнот на компьютере и выйди"))
        assertNull(command("Джарвис, запусти консоль на компьютере"))
    }

    @Test fun statusExpiresAndRejectsBadInput() {
        val s = "1000 20 31 40 0123456789abcdef"
        assertEquals(31, DeskLink.parse(s, 1001)?.gpu)
        assertNull(DeskLink.parse(s, 1030))
        assertNull(DeskLink.parse(s, 910))
        assertNull(DeskLink.parse(s.replace("31", "110"), 1001))
        assertNull(DeskLink.parse("bad", 1001))
        assertEquals("CPU 20%   RAM 40%", DeskLoadDisplay().update(DeskLink.parse(s.replace("31", "-"), 1001)).text)
    }

    @Test fun loadColorsRequireDistinctSamplesAndResetAfterDisconnect() {
        val display = DeskLoadDisplay()
        val high = DeskLink.Stats(90, 75, 74, "a")
        fun colors(stats: DeskLink.Stats?) = display.update(stats).spanStyles.map { it.item.color }
        val normal = Color.Unspecified
        val amber = Color(0xFFFFC247)
        val red = Color(0xFFFF6464)
        val plain = List(3) { normal }
        assertEquals(plain, colors(high))
        assertEquals(plain, colors(high))
        assertEquals(listOf(red, amber, normal), colors(high.copy(nonce = "b")))
        assertEquals(listOf(normal, normal), colors(DeskLink.Stats(10, null, 95, "c")))
        assertEquals(listOf(normal, normal, red), colors(DeskLink.Stats(10, 99, 95, "d")))
        assertTrue(display.update(null).isEmpty())
        assertEquals(plain, colors(high))
    }

    @Test fun temperaturesAreIndependentAndImmediate() {
        val display = DeskLoadDisplay()
        fun sample(cpu: String, gpu: String, id: Int) = display.update(
            DeskLink.parse("1000 20 31 40 $cpu $gpu 0123456789abcde$id", 1001))
        val warm = sample("85", "87", 1)
        assertEquals("CPU 20%  85 °C   GPU 31%  87 °C   RAM 40%", warm.text)
        assertEquals(Color(0xFFFFC247), warm.spanStyles[1].item.color)
        assertEquals(Color(0xFFFF6464), warm.spanStyles[3].item.color)
        val hot = sample("95", "80", 2)
        assertEquals(Color(0xFFFF6464), hot.spanStyles[1].item.color)
        assertEquals(Color(0xFFFFC247), hot.spanStyles[3].item.color)
        assertTrue(sample("84", "79", 3).spanStyles.all { it.item.color == Color.Unspecified })
        assertEquals("CPU 20%   GPU 31%  42 °C   RAM 40%", sample("-", "42", 4).text)
        assertEquals("CPU 20%   GPU 31%   RAM 40%", sample("0", "999", 5).text)
    }

    @Test fun legionModesChangeWithoutLosingTemperaturesOrCommands() {
        val display = DeskLoadDisplay()
        val modes = listOf("1" to "Тихий", "2" to "Сбалансированный", "3" to "Производительность",
            "-" to null, "9" to null)
        modes.forEachIndexed { index, (code, title) ->
            val nonce = "0123456789abcde$index"
            val stats = requireNotNull(DeskLink.parse("1000 21 31 40 54 42 $code $nonce", 1001))
            assertEquals(nonce, stats.nonce)
            val suffix = title?.let { "    ·    Legion — $it" }.orEmpty()
            assertEquals("CPU 21%  54 °C   GPU 31%  42 °C   RAM 40%$suffix", display.update(stats).text)
        }
    }
}
