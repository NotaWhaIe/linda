package com.skycatslab.angelika

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.util.ArrayDeque

internal fun wakeDryRun(context: Context): Boolean = BuildConfig.DEBUG && runCatching {
    val file = File(context.cacheDir, "wake.dry")
    file.length() in 1..24 && file.readText().trim().toLong() - System.currentTimeMillis() in 1..900_000L
}.getOrDefault(false)

/** Private in-memory pipe. Only the paired desktop's render features enter this process. */
internal class PlaybackReference(private val context: Context) {
    internal data class Frame(val end: Long, val values: IntArray)
    private val frames = ArrayDeque<Frame>()
    @Volatile private var closed = false
    private var worker: Thread? = null

    fun start() {
        worker = Thread({
            val path = File(context.cacheDir, "wake.ref").path
            try {
                if (!File(path).exists()) Os.mkfifo(path, 384) // 0600
                check(OsConstants.S_ISFIFO(Os.lstat(path).st_mode))
                val fd = Os.open(path, OsConstants.O_RDWR or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
                try {
                    val wait = arrayOf(StructPollfd().apply {
                        this.fd = fd
                        events = OsConstants.POLLIN.toShort()
                    })
                    val buffer = ByteArray(1024)
                    val line = ByteArray(92)
                    var filled = 0
                    var last = 0L
                    var sequence = -1
                    while (!closed) {
                        if (Os.poll(wait, 200) <= 0) continue
                        val n = Os.read(fd, buffer, 0, buffer.size)
                        if (n <= 0) break
                        for (i in 0 until n) {
                            if (buffer[i].toInt() != 10) {
                                if (filled < line.size) line[filled] = buffer[i]
                                filled++
                                continue
                            }
                            val complete = filled == line.size
                            filled = 0
                            if (!complete) continue
                            val block = runCatching { android.util.Base64.decode(line, 0) }.getOrNull() ?: continue
                            if (block.size != 68 || String(block, 0, 4, Charsets.US_ASCII) != "LPR1") continue
                            val now = SystemClock.elapsedRealtime()
                            val id = (0..3).sumOf { (block[4+it].toInt() and 255) shl (8*it) }
                            val reset = id != sequence+1 || now-last !in -150..300
                            if (reset) last = now else last += 100 + ((now-last-100)/4).coerceIn(-25, 30)
                            sequence = id
                            synchronized(frames) {
                                if (reset) frames.clear()
                                if (KernelWebcam.signedLinkLive()) {
                                    repeat(5) { row ->
                                        frames.addLast(Frame(last - (4-row)*20, IntArray(12) {
                                            block[8 + row*12 + it].toInt() and 255
                                        }))
                                    }
                                    while (frames.size > 220) frames.removeFirst()
                                } else frames.clear()
                            }
                            if (id == 0) MonitorLog.add(context, "WAKE_REFERENCE_READY")
                        }
                    }
                } finally {
                    Os.close(fd)
                }
            } catch (_: Exception) {
                if (!closed) MonitorLog.add(context, "WAKE_REFERENCE_UNAVAILABLE")
            }
        }, "LindaPlayback").apply { start() }
    }

    fun close() {
        closed = true
        worker?.join(350)
        synchronized(frames) { frames.clear() }
    }

    fun snapshot(endMs: Long): List<Frame> = synchronized(frames) {
        if (frames.isEmpty() || frames.last.end - endMs !in -550..900) emptyList()
        else frames.toList()
    }

    fun match(snapshot: List<Frame>, pcm: ByteArray, endMs: Long, region: WakeRegion): Double? {
        val n = pcm.size / 640
        val first = region.start
        val limit = region.end
        if (limit - first < 12) return null
        val startMs = endMs - n * 20L
        val output = snapshot.filter { it.end in (startMs + first*20 - 500)..(startMs + limit*20 + 350) }
            .map { it.values }
        if (output.size < limit - first) return null
        return PlaybackMatch.similarity((first until limit).map {
            PlaybackMatch.features(pcm, it * 640)
        }, output)
    }
}
