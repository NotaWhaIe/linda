package com.skycatslab.angelika

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import kotlin.concurrent.thread

/** One private FIFO per process. The node has no payload on disk. */
internal object DeskPipe {
    private data class Sample(val line: String, val received: Long, val duplex: Boolean)
    @Volatile private var latest: Sample? = null
    @Volatile private var wifi: Sample? = null

    fun wifiStats(): DeskLink.Stats? {
        val sample = wifi ?: return null
        if (SystemClock.elapsedRealtime() - sample.received !in 0..25_000L) return null
        return DeskLink.parse(sample.line, System.currentTimeMillis() / 1000)
    }
    @Volatile private var started = false

    fun stats(): DeskLink.Stats? {
        val sample = latest ?: return null
        if (SystemClock.elapsedRealtime() - sample.received !in 0..25_000L) return null
        return DeskLink.parse(sample.line, System.currentTimeMillis() / 1000)
    }

    // Keep the original marker across a disconnect. Only a new sample may trigger a retry.
    fun receivedAt(): Long = latest?.received ?: 0L

    fun duplex() = latest?.let { it.duplex &&
        SystemClock.elapsedRealtime() - it.received in 0..15_000L } == true

    val proof = ProofMailbox()

    @Synchronized fun start(cache: File) {
        if (started) return
        started = true
        thread(name = "LindaDeskPipe", isDaemon = true) {
            val path = File(cache, "desk.pipe").path
            while (true) {
                try {
                    val out = File(cache, "desk.out").path
                    for (fifo in listOf(out, path)) {
                        if (!File(fifo).exists()) Os.mkfifo(fifo, 384) // 0600
                        check(OsConstants.S_ISFIFO(Os.lstat(fifo).st_mode))
                    }
                    listen(path, out)
                } catch (_: Exception) {
                    // Cache eviction or a temporary open failure. Legacy bridges still use desk.status.
                    Thread.sleep(2000)
                }
            }
        }
    }

    private fun listen(path: String, out: String) {
        val fd = Os.open(path, OsConstants.O_RDWR or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
        try {
            val inode = Os.fstat(fd).st_ino
            val wait = arrayOf(StructPollfd().apply {
                this.fd = fd
                events = OsConstants.POLLIN.toShort()
            })
            val buffer = ByteArray(1024)
            val lines = DeskLines(400)
            while (true) {
                val ready = Os.poll(wait, 4000)
                if (Os.lstat(path).st_ino != inode || !File(out).exists()) return
                if (ready == 0) continue
                val count = Os.read(fd, buffer, 0, buffer.size)
                if (count <= 0) return
                lines.feed(buffer, count) { packet ->
                    when {
                        packet == "Q" -> sendChallenge(out)
                        packet.startsWith("R ") -> proof.accept(packet.substring(2))
                        packet.startsWith("W3 ") -> {
                            val line = packet.substring(3)
                            if (validSample(line)) wifi = Sample(line, SystemClock.elapsedRealtime(), false)
                        }
                        else -> {
                            val line = packet.removePrefix("D2 ")
                            // Receipt wakes the USB verifier even when PC and phone clocks differ.
                            // stats() still enforces the original time limit for commands and display.
                            if (validSample(line))
                                latest = Sample(line, SystemClock.elapsedRealtime(), packet != line)
                        }
                    }
                }
            }
        } finally {
            Os.close(fd)
        }
    }

    fun validSample(line: String): Boolean {
        if (line.length !in 1..128) return false
        val sent = line.substringBefore(' ').toLongOrNull() ?: return false
        return DeskLink.parse(line, sent) != null
    }

    private fun sendChallenge(path: String) {
        val bytes = (proof.current().orEmpty() + "\n").toByteArray(Charsets.US_ASCII)
        // The PC opens its read end before sending Q. Never block if it disconnected.
        runCatching {
            val out = Os.open(path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or
                OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
            try { Os.write(out, bytes, 0, bytes.size) } finally { Os.close(out) }
        }
    }
}

internal class DeskLines(private val limit: Int = 128) {
    private val line = StringBuilder()
    private var invalid = false

    fun feed(bytes: ByteArray, count: Int, consume: (String) -> Unit) {
        for (index in 0 until count) {
            val value = bytes[index].toInt()
            when {
                value == 10 -> {
                    if (!invalid && line.isNotEmpty()) consume(line.toString())
                    line.clear()
                    invalid = false
                }
                value !in 32..126 || line.length >= limit -> invalid = true
                !invalid -> line.append(value.toChar())
            }
        }
    }
}
