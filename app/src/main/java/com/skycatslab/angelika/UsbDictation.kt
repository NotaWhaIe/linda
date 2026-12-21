package com.skycatslab.angelika

import android.os.SystemClock
import androidx.compose.runtime.mutableStateOf
import java.util.concurrent.ArrayBlockingQueue

internal fun needsUsbKeepAlive(lastPoll: Long, now: Long, visible: Boolean) =
    !visible || lastPoll == 0L || now - lastPoll !in 0..900

internal fun UsbDemand.micRequestId(allowed: Boolean, leaseAge: Long, statusAge: Long): Int =
    if (allowed && micOnly && leaseAge in 0..900 && statusAge in 0..400) audioId else 0

/** An id can be reused after a pause or reconnect. Only the exact same
 * ticket may survive from before AudioRecord.read to the USB writer. */
internal class UsbMicRoute {
    class Ticket(val id: Int)
    @Volatile var ticket: Ticket? = null
        private set
    fun select(id: Int) {
        if (id != (ticket?.id ?: 0)) ticket = if (id > 0) Ticket(id) else null
    }
    fun accepts(t: Ticket?, id: Int) = t != null && t === ticket && t.id == id
}

// A brief open and close while Vosk is decoding must invalidate the entire utterance.
internal class UsbStandby {
    class Window(val epoch: Long)
    @Volatile var current: Window? = null
        private set

    fun update(epoch: Long, state: UsbDemand, gapMs: Long) {
        if (!state.linked || state.id != 0 || state.audioId != 0 || state.mic || state.video) {
            current = null
        } else if (current?.epoch != epoch || gapMs !in 0..400) {
            current = Window(epoch)
        }
    }
}

internal fun usbNameMatches(phrase: String, name: String, seconds: Double, confidence: Double) =
    "[unk]" !in phrase && seconds >= 0.30 && confidence >= 0.8 &&
        AssistantVoiceCommandParser.isBareName(phrase, name)

/** Actual Voice completion is asynchronous. A rejected launch returns immediately. */
internal inline fun handoffPcMic(release: () -> Unit, launch: () -> Unit,
                                 pending: () -> Boolean, resume: () -> Unit) {
    release()
    try {
        launch()
    } finally {
        if (!pending()) resume()
    }
}

internal object UsbDictation {
    val ready = mutableStateOf(false)
    val active = mutableStateOf(false)
    private val firstBlock = mutableStateOf<UsbMicRoute.Ticket?>(null)
    val sendingAudio get() = firstBlock.value?.let { it === ticket } == true
    @Synchronized fun progress(request: UsbMicRoute.Ticket, moving: Boolean) {
        if (request === ticket) firstBlock.value = request.takeIf { moving }
    }
    @Synchronized fun silenced(request: UsbMicRoute.Ticket) {
        if (request !== ticket) return
        route?.select(0)
        firstBlock.value = null
        blocks.clear()
        refresh()
    }
    class Block(val ticket: UsbMicRoute.Ticket, val time: Long, val samples: ByteArray)
    private val blocks = ArrayBlockingQueue<Block>(8)
    private var capture: WakeAudioCapture? = null
    private var owner: CassandraListeningService? = null
    @Volatile private var route: UsbMicRoute? = null
    val ticket get() = route?.ticket

    // Main thread owns the microphone. The status reader only changes the
    // request on an already authorised microphone, without waiting for Compose.
    fun prepare(service: CassandraListeningService) {
        if (capture?.active != true) {
            stop()
            val next = UsbMicRoute()
            capture = service.beginDictation(next) ?: return
            owner = service
            route = next
            ready.value = true
            android.util.Log.i("LindaUSB", "PC standby, local name enabled")
        }
        refresh()
        val sending = ticket != null
        if (active.value != sending) {
            active.value = sending
            if (!sending) CassandraState.micInputLevel.floatValue = 0f
            android.util.Log.i("LindaUSB", if (sending) "USB microphone on" else "USB microphone off, PC standby")
        }
    }

    @Synchronized fun refresh() {
        val current = route ?: return
        val before = current.ticket
        current.select(KernelWebcam.micRequest())
        if (before !== current.ticket) {
            firstBlock.value = null
            blocks.clear()
        }
    }

    fun stop(releasing: Boolean = false) {
        val mic = capture ?: return
        synchronized(this) {
            route?.select(0)
            route = null
            blocks.clear()
        }
        capture = null
        firstBlock.value = null
        if (!releasing) mic.dictate(null)
        active.value = false
        ready.value = false
        CassandraState.micInputLevel.floatValue = 0f
        if (!releasing) owner?.endDictation()
        owner = null
        android.util.Log.i("LindaUSB", "PC microphone released")
    }

    @Synchronized fun offer(t: UsbMicRoute.Ticket, data: ByteArray) {
        if (ticket !== t) return
        val item = Block(t, SystemClock.elapsedRealtime(), data.copyOf(320))
        if (!blocks.offer(item)) { blocks.poll(); blocks.offer(item) }
    }

    fun level(id: Int, packet: ByteArray) {
        if (id != ticket?.id) return
        var peak = 0
        for (i in packet.indices step 2)
            peak = maxOf(peak,kotlin.math.abs((packet[i+1].toInt() shl 8) or (packet[i].toInt() and 255)))
        CassandraState.micInputLevel.floatValue = (peak / 6500f).coerceIn(0f,1f)
    }

    fun take(id: Int): Block? {
        if (id == 0 || id != ticket?.id) return null
        while (true) {
            val b = blocks.poll() ?: return null
            if (valid(b,id)) return b
        }
    }

    fun valid(block: Block, id: Int) = route?.accepts(block.ticket, id) == true &&
        SystemClock.elapsedRealtime() - block.time in 0..90
}

/** Convert one 10 ms block of signed mono 16 kHz audio to the USB 48 kHz format. */
internal class UsbUpsampler {
    private var previous: Int? = null
    fun convert(src: ByteArray, dst: ByteArray) {
        require(src.size == 320 && dst.size == 960)
        var j = 0
        for (i in src.indices step 2) {
            val sample = (src[i+1].toInt() shl 8) or (src[i].toInt() and 255)
            val from = previous ?: sample
            for (step in 1..3) {
                val value = from + (sample-from)*step/3
                dst[j++] = value.toByte()
                dst[j++] = (value shr 8).toByte()
            }
            previous = sample
        }
    }
}

/** A host that already held the mic when Jarvis was pressed must not end
 * the call. A camera transition alone does not change the UAC generation. */
internal class UsbVoiceEnd {
    private var baseline = -1L to 0
    fun begin(key: Pair<Long, Int>) { baseline = key }
    fun isNew(key: Pair<Long, Int>?) =
        key != null && key.first == baseline.first && key.second > 0 && key != baseline

    fun take(observed: Pair<Long, Int>?, current: Pair<Long, Int>?): Boolean {
        if (!isNew(observed) || observed != current) return false
        baseline = checkNotNull(current)
        return true
    }
}
