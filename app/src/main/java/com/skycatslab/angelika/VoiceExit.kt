package com.skycatslab.angelika

/** Decisions use only the current screen and recording state. No message content. */
internal enum class PhotoGate { WRONG_WINDOW, INCOMPLETE, NO_FILE, MULTIPLE, DRAFT, NO_ATTACH, NO_SEND, DISABLED, READY }

internal enum class FrameDecision { WAIT, CAPTURE, EXPIRED }

// An inactive control can defer work briefly. It can never authorize a click.
internal fun waitForUpload(sameWindow: Boolean, refreshed: Boolean, visible: Boolean,
                           enabled: Boolean, sinceCheck: Long) =
    sameWindow && refreshed && visible && !enabled && sinceCheck in 0L until 350L

internal fun frameDecision(zeroAt: Long, frameAt: Long, now: Long) = when {
    zeroAt <= 0 || now - zeroAt !in 0L..2000L -> FrameDecision.EXPIRED
    frameAt <= zeroAt || now - frameAt !in 0L..250L -> FrameDecision.WAIT
    else -> FrameDecision.CAPTURE
}

internal fun removalLabel(description: String?) = when (description?.trim()) {
    "Удалить", "Удалить изображение", "Удалить фото", "Удалить вложение" -> true
    else -> false
}

/** Per shutter press. A hidden thumbnail needs both a new grant and an upload transition. */
internal class AttachmentCheck {
    private var uploading = false
    private var blocked = false
    private var seenGrant: Int? = null

    fun ready(gate: PhotoGate, grantIndex: Int?, attach: Boolean, send: Boolean,
              enabled: Boolean, voiceControls: Boolean, editor: Boolean): Boolean {
        // The candidate list is fixed for this pick. Never switch URI mid-upload.
        if (seenGrant != null && seenGrant != grantIndex) blocked = true
        if (grantIndex != null) seenGrant = grantIndex
        if (gate == PhotoGate.WRONG_WINDOW || gate == PhotoGate.MULTIPLE || gate == PhotoGate.DRAFT) {
            blocked = true
        }
        if (gate == PhotoGate.READY) return !blocked
        // ChatGPT can show the thumbnail only while Send is disabled.
        if (blocked || (gate != PhotoGate.NO_FILE && gate != PhotoGate.DISABLED) ||
            grantIndex == null || !attach || !send || voiceControls || !editor) {
            uploading = false
            return false
        }
        if (!enabled) uploading = true
        return gate == PhotoGate.NO_FILE && uploading && enabled
    }
}

internal class DraftReview {
    private var since: Long? = null

    fun needed(now: Long, gate: PhotoGate, empty: Boolean, send: Boolean, end: Boolean): Boolean {
        if (gate != PhotoGate.NO_FILE || !empty || !send || end) {
            since = null
            return false
        }
        val first = since ?: now.also { since = it }
        return now - first >= 3500L
    }
}

internal fun photoGate(sameWindow: Boolean, files: Int, draft: Boolean, attach: Boolean,
                       send: Boolean, enabled: Boolean, complete: Boolean): PhotoGate = when {
    !sameWindow -> PhotoGate.WRONG_WINDOW
    !complete -> PhotoGate.INCOMPLETE
    draft -> PhotoGate.DRAFT
    files == 0 -> PhotoGate.NO_FILE
    files != 1 -> PhotoGate.MULTIPLE
    !attach -> PhotoGate.NO_ATTACH
    !send -> PhotoGate.NO_SEND
    !enabled -> PhotoGate.DISABLED
    else -> PhotoGate.READY
}

internal enum class ExitStep { WAIT, CLICK, CANCEL, SHOW_CHAT }

internal fun currentVoiceNotification(category: String?, channel: String?, ongoing: Boolean,
                                      sameOwner: Boolean, actions: List<String>) =
    ongoing && sameOwner && category == "call" && channel == "voice_mode_ongoing_v2" &&
        actions.size == 2 && "Завершить" in actions &&
        ("Выключить микрофон" in actions || "Включить микрофон" in actions)

internal fun watchUnconfirmedLaunch(startAccepted: Boolean, recording: Boolean?) =
    startAccepted || recording != false

internal fun retainExit(managed: Boolean, native: Boolean, manual: Boolean, usb: Boolean) =
    managed && (native || manual || usb)

/** Wait for the picker animation and MediaStore reordering. Never replay a dispatched tap. */
internal class PickerAttempt {
    private var target: String? = null
    private var since = 0L
    var dispatched = false
        private set
    var completed = false
        private set

    fun ready(position: String?, now: Long): Boolean {
        if (position == null || position != target) {
            target = position
            since = now
            return false
        }
        return !dispatched && now - since >= 400L
    }

    fun dispatch() { dispatched = true }
    fun complete() { if (dispatched) completed = true }
    fun returned(originalWindow: Boolean) = completed && originalWindow
}

/** A request may outlive the file picker. An attempted click must never be replayed. */
internal fun exitStep(elapsed: Long, clicked: Boolean, current: Boolean,
                      sameCall: Boolean, target: Boolean): ExitStep = when {
    !sameCall -> ExitStep.SHOW_CHAT
    !clicked && !current -> ExitStep.CANCEL
    clicked -> if (elapsed < 8000) ExitStep.WAIT else ExitStep.SHOW_CHAT
    elapsed !in 0L..2000L -> ExitStep.SHOW_CHAT
    target -> ExitStep.CLICK
    else -> ExitStep.WAIT
}

internal fun voiceInactive(complete: Boolean, start: Boolean, end: Boolean, mic: Boolean,
                           recording: Boolean?, released: Boolean) =
    complete && start && !end && !mic && recording == false && released
