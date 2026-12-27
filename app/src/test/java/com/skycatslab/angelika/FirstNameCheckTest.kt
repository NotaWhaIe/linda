package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class FirstNameCheckTest {
    @Test fun retryUsesSameGainPerFrameAndLeavesHistoryUntouched() {
        val weak = ByteArray(3200) { if (it % 2 == 0) 0 else 2 }
        val loud = ByteArray(3200) { if (it % 2 == 0) 0 else 64 }
        val history = listOf(ByteArray(3200), weak, loud, weak, ByteArray(3200))
        val original = weak.clone()
        val first = FirstNameCheck.decoderInput(weak, 512.0 / 32768)
        assertFalse(first.contentEquals(weak))
        assertArrayEquals(history[0] + first + loud + first + history[4],
            FirstNameCheck.clip(history, 5, 0.1, 0.4))
        assertArrayEquals(original, weak)
        assertFalse(FirstNameCheck.confirmed("джонс", 1.0, .65))
    }

    @Test fun weakSpeechOnlyOnDecoderCopy() {
        val raw = byteArrayOf(100, 0, -100, -1)
        val original = raw.clone()
        val result = FirstNameCheck.decoderInput(raw, .02)
        assertArrayEquals(byteArrayOf(-115, 0, 115, -1), result)
        assertArrayEquals(original, raw)
        for (rms in listOf(0.0, .001, .2, Double.NaN))
            assertSame(raw, FirstNameCheck.decoderInput(raw, rms))
        val clipped = byteArrayOf(0, -128)
        assertSame(clipped, FirstNameCheck.decoderInput(clipped, .02))
    }

    @Test fun droppedInitialSoundStillRequiresExactSecondPass() {
        for (word in listOf("жарвис", "жарвиз", "джойс")) {
            assertTrue(FirstNameCheck.candidate(word, 3.0))
            assertFalse(FirstNameCheck.confirmed(word, 1.0, .6))
        }
    }

    @Test fun firstPhraseAfterDecoderResetCanRetryButStillNeedsConfirmation() {
        val firstPause = 0.04 - Double.NEGATIVE_INFINITY
        assertTrue(FirstNameCheck.candidate("джой из", firstPause))
        assertFalse(FirstNameCheck.confirmed("джой из", 1.0, .5))
        assertFalse(FirstNameCheck.candidate("джой из", Double.NaN))
        assertFalse(FirstNameCheck.candidate("джой из", 1.49))
        assertTrue(FirstNameCheck.candidate("джой из", 1.5))
    }

    @Test fun aSimilarWordAloneNeverOpensTheChat() {
        for (word in listOf("джонс", "джо", "джой с", "джо без", "джой из", "джар вис", "джарвиз")) {
            assertTrue(FirstNameCheck.candidate(word, 2.0))
            assertFalse(FirstNameCheck.candidate(word, 0.8))
            assertFalse(FirstNameCheck.confirmed(word, 1.0, .6))
        }
        for (word in listOf("джарвис", "джонс открой", "сервис", "запись", "его", "дёрнулась", "я джонс", "[unk]"))
            assertFalse(FirstNameCheck.candidate(word, 4.0))
    }

    @Test fun retryOnlyWholeShortFragments() {
        for (word in listOf("джой из дома", "джо был", "джонс сервис", "джарвис стоп", "привет джо"))
            assertFalse(FirstNameCheck.candidate(word, 10.0))
        assertFalse(FirstNameCheck.grammar("джой из").contains("\"джой\""))
        assertTrue(FirstNameCheck.grammar("джо").contains("\"джо\""))
        for (word in listOf("джо", "джой из"))
            assertTrue(FirstNameCheck.grammar(word).contains("[unk]"))
    }

    @Test fun requireStrongStandaloneResult() {
        assertTrue(FirstNameCheck.confirmed("джарвис", .81, .75))
        assertFalse(FirstNameCheck.confirmed("джарвис", .63, .72))
        assertFalse(FirstNameCheck.confirmed("джарвис", .99, .24))
        assertFalse(FirstNameCheck.confirmed("джарвис", .99, 1.4))
        assertFalse(FirstNameCheck.confirmed("джарвис", Double.NaN, .6))
        assertFalse(FirstNameCheck.confirmed("джарвис включи", 1.0, .8))
    }

    @Test fun timeOffsetsAfterLongSilenceAndReset() {
        val chunks = List(60) { byteArrayOf(it.toByte()) }
        assertArrayEquals((38..47).map { it.toByte() }.toByteArray(),
            FirstNameCheck.clip(chunks, 600, 58.0, 58.6))
        assertNull(FirstNameCheck.clip(chunks, 600, 53.9, 54.5))
        assertNull(FirstNameCheck.clip(chunks, 600, 59.7, 60.3))
        assertNull(FirstNameCheck.clip(chunks, 600, Double.NaN, 59.9))
        assertArrayEquals((0..6).map { it.toByte() }.toByteArray(),
            FirstNameCheck.clip(chunks.take(8), 8, .0, .5))
    }
}
