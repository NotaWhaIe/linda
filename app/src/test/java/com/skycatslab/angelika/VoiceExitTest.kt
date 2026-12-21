package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class VoiceExitTest {
    @Test fun thumbnailDisappearsWhenSendBecomesEnabled() {
        val proof = AttachmentCheck()
        fun observe(gate: PhotoGate, enabled: Boolean) =
            proof.ready(gate, 0, true, true, enabled, false, true)
        assertFalse(observe(PhotoGate.NO_FILE, false))
        repeat(5) { assertFalse(observe(PhotoGate.DISABLED, false)) }
        assertTrue(observe(PhotoGate.NO_FILE, true))
    }

    @Test fun disabledThumbnailAloneCanProveUploadOnlyWithTheSameGrant() {
        for (next in listOf(1, 0, null)) {
            val proof = AttachmentCheck()
            assertFalse(proof.ready(PhotoGate.DISABLED, 1, true, true, false, false, true))
            assertEquals(next == 1, proof.ready(PhotoGate.NO_FILE, next, true, true, true, false, true))
            if (next != 1) {
                assertFalse(proof.ready(PhotoGate.DISABLED, 1, true, true, false, false, true))
                assertFalse(proof.ready(PhotoGate.NO_FILE, 1, true, true, true, false, true))
                assertFalse(proof.ready(PhotoGate.READY, 1, true, true, true, false, true))
            }
        }
    }

    @Test fun disabledThumbnailNeedsTheSameControlsAsHiddenUpload() {
        for (i in 0..31) {
            fun flag(n: Int) = i and (1 shl n) != 0
            val proof = AttachmentCheck()
            assertFalse(proof.ready(PhotoGate.DISABLED, if (flag(0)) 0 else null,
                flag(1), flag(2), false, flag(3), flag(4)))
            assertEquals(i == 23, proof.ready(PhotoGate.NO_FILE, 0, true, true, true, false, true))
        }
    }

    @Test fun onlyFreshDisabledButtonCanDeferFullAttachmentCheck() {
        for (i in 0..15) for (elapsed in listOf(-1L, 0L, 349L, 350L, 900L)) {
            fun flag(n: Int) = i and (1 shl n) != 0
            assertEquals(i == 7 && elapsed in 0L..349L,
                waitForUpload(flag(0), flag(1), flag(2), flag(3), elapsed))
        }
    }

    @Test fun captureOnlyFreshFramesAfterZero() {
        assertEquals(FrameDecision.EXPIRED, frameDecision(0, 10, 15))
        assertEquals(FrameDecision.WAIT, frameDecision(1000, 1000, 1100))
        assertEquals(FrameDecision.WAIT, frameDecision(1000, 1100, 1099))
        assertEquals(FrameDecision.WAIT, frameDecision(1000, 1010, 1261))
        assertEquals(FrameDecision.CAPTURE, frameDecision(1000, 1100, 1140))
        assertEquals(FrameDecision.CAPTURE, frameDecision(1000, 2750, 3000))
        assertEquals(FrameDecision.EXPIRED, frameDecision(1000, 3000, 3001))
    }

    @Test fun slowWindowCheckWaitsForNextFrameInsteadOfCancelling() {
        assertEquals(FrameDecision.WAIT, frameDecision(1076, 1170, 1492))
        assertEquals(FrameDecision.CAPTURE, frameDecision(1076, 1500, 1524))
    }

    @Test fun onlyChatGptOngoingVoiceActionCanEndPhotoCall() {
        val actions = listOf("Завершить", "Выключить микрофон")
        for (i in 0..15) {
            fun flag(n: Int) = i and (1 shl n) != 0
            assertEquals(i == 15, currentVoiceNotification(if (flag(0)) "call" else "msg",
                if (flag(1)) "voice_mode_ongoing_v2" else "other", flag(2), flag(3), actions))
        }
        for (bad in listOf(actions.take(1), actions + "Завершить", listOf("Завершить", "Завершить"),
            listOf("Завершить чат", "Выключить микрофон"))) {
            assertFalse(currentVoiceNotification("call", "voice_mode_ongoing_v2", true, true, bad))
        }
    }
    @Test fun launchTimeoutIsNotProofOfCallEnd() {
        for (recording in listOf(true, false, null)) {
            assertTrue(watchUnconfirmedLaunch(true, recording))
            assertEquals(recording != false, watchUnconfirmedLaunch(false, recording))
        }
    }

    @Test fun hiddenPhotoNeedsNewGrantAndUploadInSameAttempt() {
        val gate = PhotoGate.NO_FILE
        val proof = AttachmentCheck()
        assertFalse(proof.ready(gate, 0, true, true, true, false, true))
        assertFalse(proof.ready(gate, 0, true, true, false, false, true))
        assertTrue(proof.ready(gate, 0, true, true, true, false, true))
        assertFalse(AttachmentCheck().ready(gate, 0, true, true, true, false, true))
    }

    @Test fun incompleteOrAmbiguousHiddenPhotoCannotSend() {
        for (i in 0..31) {
            fun flag(n: Int) = i and (1 shl n) != 0
            val proof = AttachmentCheck()
            val gate = PhotoGate.NO_FILE
            assertFalse(proof.ready(gate, if (flag(0)) 0 else null, flag(1), flag(2), false, flag(3), flag(4)))
            assertEquals(i == 23, proof.ready(gate, 0, true, true, true, false, true))
            assertEquals(i == 23, proof.ready(gate, if (flag(0)) 0 else null, flag(1), flag(2), true, flag(3), flag(4)))
        }
        for (gate in listOf(PhotoGate.MULTIPLE, PhotoGate.DRAFT, PhotoGate.WRONG_WINDOW)) {
            val proof = AttachmentCheck()
            assertFalse(proof.ready(gate, 0, true, true, false, false, true))
            assertFalse(proof.ready(PhotoGate.NO_FILE, 0, true, true, false, false, true))
            assertFalse(proof.ready(PhotoGate.NO_FILE, 0, true, true, true, false, true))
            assertFalse(proof.ready(PhotoGate.READY, null, true, true, true, false, true))
        }
        assertTrue(AttachmentCheck().ready(PhotoGate.READY, null, true, true, true, false, true))
        assertEquals(PhotoGate.DRAFT, photoGate(true, 0, true, true, true, true, true))
    }

    @Test fun hiddenPreviewGoesToReviewWithoutSending() {
        val review = DraftReview()
        val blocked = photoGate(true, 0, false, true, true, true, true)
        assertEquals(PhotoGate.NO_FILE, blocked)
        assertFalse(review.needed(4665, blocked, true, true, false))
        assertFalse(review.needed(8000, blocked, true, true, false))
        assertTrue(review.needed(8200, blocked, true, true, false))
        assertFalse(review.needed(8500, blocked, false, true, false))
        assertFalse(review.needed(8700, blocked, true, true, false))
        assertFalse(review.needed(12500, PhotoGate.READY, true, true, false))
        assertFalse(review.needed(16000, blocked, true, true, true))
    }

    @Test fun onlyExactAttachmentActionsQualify() {
        assertTrue(removalLabel("Удалить"))
        assertTrue(removalLabel("Удалить изображение"))
        assertTrue(removalLabel("Удалить вложение"))
        assertFalse(removalLabel("Удалить сообщение"))
        assertFalse(removalLabel("Удалить чат"))
        assertFalse(removalLabel(null))
    }

    @Test fun pickerTapIsNotProofOfAttachment() {
        val attempt = PickerAttempt()
        assertFalse(attempt.ready("row1", 0))
        assertFalse(attempt.ready("row2", 350))
        assertFalse(attempt.ready("row2", 680))
        assertFalse(attempt.ready(null, 700))
        assertFalse(attempt.ready("row2", 800))
        assertTrue(attempt.ready("row2", 1200))
        attempt.dispatch()
        assertFalse(attempt.returned(true))
        attempt.complete()
        assertFalse(attempt.returned(false))
        assertFalse(attempt.ready("row2", 2200))
        assertTrue(attempt.returned(true))
    }

    @Test fun pickerDoesNotConsumeNewMicRequest() {
        val requests = UsbVoiceEnd()
        requests.begin(9L to 3)
        val key = 9L to 4
        assertTrue(requests.take(key, key))
        val exit = UsbVoiceTransfer(key, 14L, 7)
        assertEquals(ExitStep.WAIT, exitStep(0, exit.clicked, true, true, false))
        assertEquals(ExitStep.CLICK, exitStep(560, exit.clicked, true, true, true))
        assertTrue(exit.claimClick(key, 14L, 7, true))
        assertEquals(ExitStep.WAIT, exitStep(900, exit.clicked, false, true, true))
        assertFalse(exit.claimClick(key, 14L, 7, true))
        assertFalse(requests.take(key, key))
    }

    @Test fun missingControlsAfterPhotoExposeChatEvenIfAudioContinues() {
        assertEquals(ExitStep.WAIT, exitStep(1900, false, true, true, false))
        assertEquals(ExitStep.SHOW_CHAT, exitStep(2001, false, true, true, false))
        assertEquals(ExitStep.SHOW_CHAT, exitStep(8000, true, true, true, true))
        assertFalse(voiceInactive(true, true, false, false, true, true))
    }

    @Test fun neverClickAfterCancellationOrSessionChange() {
        assertEquals(ExitStep.CANCEL, exitStep(50, false, false, true, true))
        assertEquals(ExitStep.SHOW_CHAT, exitStep(50, false, true, false, true))
        assertEquals(ExitStep.SHOW_CHAT, exitStep(2001, false, true, true, true))
    }

    @Test fun homeDuringExitKeepsTheObserverButNormalHomeIsRespected() {
        assertTrue(retainExit(true, true, false, false))
        assertTrue(retainExit(true, false, true, false))
        assertTrue(retainExit(true, false, false, true))
        assertFalse(retainExit(true, false, false, false))
        assertFalse(retainExit(false, true, true, true))
    }

    @Test fun onlyConfirmedInactiveVoiceReleasesMic() {
        for (i in 0..31) for (recording in listOf(null, false, true)) {
            fun flag(n: Int) = i and (1 shl n) != 0
            assertEquals(i == 19 && recording == false,
                voiceInactive(flag(0), flag(1), flag(2), flag(3), recording, flag(4)))
        }
    }

    @Test fun photoCannotSendTextExtraFilesOrWrongWindow() {
        for (files in 0..2) for (i in 0..63) {
            fun flag(n: Int) = i and (1 shl n) != 0
            val gate = photoGate(flag(0), files, flag(1), flag(2), flag(3), flag(4), flag(5))
            assertEquals(files == 1 && i == 61, gate == PhotoGate.READY)
        }
    }
}
