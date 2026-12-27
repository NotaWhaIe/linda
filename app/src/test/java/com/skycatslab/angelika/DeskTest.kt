package com.skycatslab.angelika

import androidx.compose.ui.graphics.Color
import org.junit.Assert.*
import org.junit.Test

class DeskTest {
    @Test fun countdownUsesWeeklyResetAndNotSpareExpiry() {
        val now = 1798189000L
        val token = "0123456789abcdef"
        fun sample(reset: String) = requireNotNull(DeskLink.parse(
            "$now 20 31 40 52 47 3 98 $reset 1 1798190000 18 65 334 $token", now))
        val stats = sample("1798792753")
        assertEquals(1798792753L, stats.resetAt)
        assertEquals("6д 23ч", stats.resetIn)
        assertEquals("<1ч", stats.expiresIn)
        for (invalid in listOf("-", "$now", "${now + 604861}")) {
            assertNull(sample(invalid).resetAt)
            assertNull(sample(invalid).resetIn)
        }
        assertNull(DeskLink.parse("$now 20 31 40 $token", now)?.resetIn)
    }

    @Test fun memoryAndDriveFieldsPreserveBothTimers() {
        val token = "0123456789abcdef"
        val header = "1000 20 31 40 52 47 3 98 605799 1 3700"
        val line = "$header 18 65 334 $token"
        assertTrue(DeskPipe.validSample(line))
        val stats = requireNotNull(DeskLink.parse(line, 1000))
        assertEquals(token, stats.nonce)
        assertEquals("6д 23ч", stats.resetIn)
        assertEquals("<1ч", stats.expiresIn)
        assertTrue(stats.expiresSoon)
        assertEquals(98, stats.weeklyRemaining)
        assertTrue(DeskLoadDisplay().update(stats).text.contains("VRAM 18%   RAM 40%   C: 65% (своб. 334 ГиБ)"))
        assertNull(DeskLink.parse("$header $token", 1000)?.diskUsed)
        val unknown = requireNotNull(DeskLink.parse("$header - 101 -1 $token", 1000))
        assertNull(unknown.vram)
        assertNull(unknown.diskUsed)
        assertNull(unknown.freeGiB)
        assertEquals(40, unknown.ram)
        val full = requireNotNull(DeskLink.parse("$header 0 100 0 $token", 1000))
        assertEquals(0, full.vram)
        assertEquals(0L, full.freeGiB)
    }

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

    @Test fun weeklyQuotaIsOptionalAndDoesNotReplaceModeOrNonce() {
        val token = "0123456789abcdef"
        val prefix = "1000 20 31 40 52 47 3"
        assertNull(DeskLink.parse("$prefix $token", 1001)?.weeklyRemaining)
        for (n in listOf(0, 63, 100, -1, 101)) {
            val stats = requireNotNull(DeskLink.parse("$prefix $n $token", 1001))
            assertEquals(n.takeIf { it in 0..100 }, stats.weeklyRemaining)
            assertEquals(DeskLink.LegionMode.PERFORMANCE, stats.mode)
            assertEquals(token, stats.nonce)
        }
    }

    @Test fun countdownAndSpareResetsAreIndependent() {
        fun sample(seconds: Long, spares: String = "1") = requireNotNull(DeskLink.parse(
            "1000 20 31 40 52 47 3 61 ${1000 + seconds} $spares 0123456789abcdef", 1000))
        assertEquals("3д 22ч", sample(338400).resetIn)
        assertEquals("1д 0ч", sample(86400).resetIn)
        assertEquals("1ч", sample(3600).resetIn)
        assertEquals("<1ч", sample(3599).resetIn)
        assertNull(sample(0).resetIn)
        assertNull(sample(0).weeklyRemaining)
        assertEquals(1, sample(0).spareResets)
        assertNull(sample(3600, "-").spareResets)
        assertEquals(0, sample(3600, "0").spareResets)
    }

    @Test fun spareExpiryIsIndependentOfWeeklyReset() {
        fun sample(count: String, expires: String) = requireNotNull(DeskLink.parse(
            "1000 20 31 40 52 47 3 61 4600 $count $expires 0123456789abcdef", 1000))
        assertEquals("2д 16ч", sample("1", "231400").expiresIn)
        assertEquals("1ч", sample("1", "231400").resetIn)
        assertEquals("<1ч", sample("1", "1001").expiresIn)
        assertFalse(sample("1", "87400").expiresSoon)
        assertTrue(sample("1", "87399").expiresSoon)
        assertFalse(sample("0", "1001").expiresSoon)
        assertFalse(sample("1", "1000").expiresSoon)
        assertNull(sample("1", "1000").expiresIn)
        assertNull(sample("0", "4600").expiresIn)
        assertNull(sample("1", "-").expiresIn)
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
            val suffix = title?.let { "   $it" }.orEmpty()
            assertEquals("CPU 21%  54 °C   GPU 31%  42 °C   RAM 40%$suffix", display.update(stats).text)
        }
    }
}
