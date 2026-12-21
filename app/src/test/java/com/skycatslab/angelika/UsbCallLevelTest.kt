package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import kotlin.random.Random

class UsbCallLevelTest {
    private fun block(f: (Int) -> Int): ByteArray {
        val data = ByteBuffer.allocate(960).order(ByteOrder.LITTLE_ENDIAN)
        repeat(480) { data.putShort(f(it).toShort()) }
        return data.array()
    }

    private fun ByteArray.values(): List<Int> {
        val b = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
        return List(480) { b.short.toInt() }
    }

    private fun ByteArray.rms() = sqrt(values().sumOf { it.toDouble()*it } / 480.0)
    private fun tone(amplitude: Int) = block { (amplitude*sin(2*PI*it/160)).roundToInt() }
    private fun syllable(amplitude: Int, index: Int) = tone(if (index%20<12) amplitude else amplitude/3)

    @Test fun silenceAndBackground() {
        val level = UsbCallLevel()
        val rng = Random(21)
        repeat(500) {
            val zero = ByteArray(960)
            level.process(zero)
            assertArrayEquals(ByteArray(960),zero)
        }
        repeat(200) {
            val bg = block { rng.nextInt(-12,13) }
            level.process(bg)
            assertTrue(bg.rms() < 9.0)
        }
    }

    @Test fun softStartAndPause() {
        val level = UsbCallLevel()
        val rng = Random(17)
        repeat(200) {
            val word = syllable(360,it)
            level.process(word)
            if (it >= 30 && it%20==10) assertTrue(word.rms() in 2500.0..3150.0)
        }
        repeat(120) { i ->
            val pause = block { rng.nextInt(-12,13) }
            level.process(pause)
            if (i>60) assertTrue(pause.rms()<9.0)
        }
    }

    @Test fun impulseAfterQuietSpeechAndRecovery() {
        val level = UsbCallLevel()
        repeat(70) { level.process(syllable(320,it)) }
        for (amplitude in listOf(-32768,32767)) {
            val pop = block { if (it==0) amplitude else 0 }
            level.process(pop)
            assertEquals(amplitude.sign,pop.values().first().sign)
            assertTrue(pop.values().all { abs(it)<=27000 })
        }
        repeat(100) {
            val loud = tone(31500)
            level.process(loud)
            assertTrue(loud.values().all { abs(it)<=27000 })
        }
        repeat(200) {
            val soft = syllable(390,it)
            level.process(soft)
            if (it>155 && it%20==10) assertTrue(soft.rms() in 2550.0..3150.0)
        }
    }

    @Test fun loudPauseThenQuiet() {
        val level = UsbCallLevel()
        repeat(70) { level.process(syllable(30000,it)) }
        repeat(200) { level.process(ByteArray(960)) }
        repeat(20) {
            val first = tone(420)
            level.process(first)
            if (it>=10) assertTrue(first.rms()>2000.0)
        }
    }

    @Test fun steadyRoomThenVoiceThenRoom() {
        val rng = Random(45)
        val level = UsbCallLevel()
        repeat(400) { i ->
            val voice = i in 100..219 && i%20<12
            val data = block { rng.nextInt(-510,511) + if (voice) (1500*sin(2*PI*it/160)).roundToInt() else 0 }
            level.process(data)
            if (i in 10..95 || i>=300) assertTrue(data.rms()<380)
            if (voice && i%20==10 && i>=140) assertTrue(data.rms()>2100)
        }
    }

    @Test fun sustainedQuietSyllablesStayAudible() {
        val level = UsbCallLevel()
        repeat(600) {
            val data = syllable(150,it)
            level.process(data)
            if (it>=50 && it%20==10) assertTrue(data.rms()>1300)
        }
    }

    @Test fun newCallHasNoHistory() {
        val level = UsbCallLevel()
        repeat(150) { level.process(tone(400)) }
        level.reset()
        val a=tone(1100)
        val b=a.copyOf()
        level.process(a)
        UsbCallLevel().process(b)
        assertArrayEquals(b,a)
        assertTrue(a.values()[37]>0 && a.values()[122]<0)
    }

    @Test fun noDcBoostOrSteadyFanBoost() {
        val level = UsbCallLevel()
        repeat(300) {
            val fan = tone(130)
            level.process(fan)
            if (it>200) assertTrue(fan.rms()<100.0)
        }
        repeat(50) {
            val dc = block { 1000 }
            level.process(dc)
            if (it>20) assertTrue(dc.rms()<1.0)
        }
    }

    @Test(expected=IllegalArgumentException::class)
    fun requireFullBlock() = UsbCallLevel().process(ByteArray(958))
}
