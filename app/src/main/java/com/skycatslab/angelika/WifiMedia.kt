package com.skycatslab.angelika

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** Demand is renewed by the paired desktop only while a capture client reads samples.
 * Stopping on the phone suppresses the request until the application releases it. */
internal class WifiDemand {
    @Volatile private var mask = 0
    @Volatile private var seen = -10000L
    @Volatile private var blocked = 0
    @Volatile private var generation = 0x40000000

    @Synchronized fun update(value: Int, now: Long) {
        require(value in 0..3)
        if (value and 1 != 0 && mic(now) == 0 && blocked and 1 == 0) generation++
        blocked = blocked and value
        mask = value
        seen = now
    }

    @Synchronized fun stop(bits: Int) { blocked = blocked or (mask and bits) }
    fun live(now: Long) = now - seen in 0..850
    fun mic(now: Long) = if (live(now) && (mask and blocked.inv() and 1) != 0) generation else 0
    fun video(now: Long) = live(now) && (mask and blocked.inv() and 2) != 0
}

internal object WifiMedia {
    private val ui = Handler(Looper.getMainLooper())
    private val frames = ArrayBlockingQueue<Webcam.Frame>(1)
    private val demand = WifiDemand()
    private fun now() = SystemClock.elapsedRealtime()
    @Volatile private var foregroundAt = -10000L
    @Volatile private var allowed = false
    @Volatile private var videoLive = -10000L
    @Volatile private var peer: Socket? = null

    fun available() = allowed && demand.live(now())
    fun videoRequested() = available() && demand.video(now())
    fun micKey() = if (available() && !KernelWebcam.micPaused) demand.mic(now()) else 0
    fun visible() = now() - foregroundAt in 0..700
    fun micRequest() = if (visible()) micKey() else 0
    fun videoConnected() = videoRequested() && now() - videoLive in 0..700
    fun offer(frame: Webcam.Frame) = videoRequested() && visible() && frames.offer(frame)
    fun stop(bits: Int) {
        demand.stop(bits)
        UsbDictation.refresh()
    }
    fun focus(eligible: Boolean, visible: Boolean) {
        allowed = eligible
        foregroundAt = if (eligible && visible) now() else -10000L
        if (!eligible || !visible) UsbDictation.refresh()
    }

    fun listen(tls: SSLContext, pin: ByteArray, phone: String, pc: String, valid: () -> Boolean) {
        tls.serverSocketFactory.createServerSocket(37563, 1, InetAddress.getByName(phone)).use { server ->
            server.soTimeout = 1000
            while (valid()) {
                val socket = try { server.accept() as SSLSocket } catch (_: SocketTimeoutException) { continue }
                socket.use {
                    if (socket.inetAddress.hostAddress == pc)
                        runCatching { transfer(socket, pin, valid) }
                }
            }
        }
    }

    private fun transfer(socket: SSLSocket, pin: ByteArray, valid: () -> Boolean) {
        val input = WifiTls.authenticate(socket, pin, 0x4c415631) // LAV1
        socket.tcpNoDelay = true
        socket.soTimeout = 1200
        val out = DataOutputStream(socket.outputStream)
        synchronized(this) {
            check(valid())
            peer = socket
        }
        try {
            out.writeByte(1)
            thread(name = "LindaWifiDemand", isDaemon = true) {
                try {
                    while (true) {
                        val mask = input.readUnsignedByte()
                        synchronized(this) {
                            check(peer === socket && valid())
                            demand.update(mask, now())
                        }
                    }
                } catch (_: Exception) {} finally { runCatching { socket.close() } }
            }
            var lastMic = 0
            var resample = UsbUpsampler()
            val level = UsbCallLevel()
            val pcm = ByteArray(960)
            val jpeg = ByteArrayOutputStream(90000)
            while (peer === socket && !socket.isClosed) {
                val mic = micRequest()
                if (mic != lastMic) {
                    level.reset()
                    resample = UsbUpsampler()
                    lastMic = mic
                }
                val sample = if (mic != 0) UsbDictation.take(mic) else null
                if (sample != null) {
                    resample.convert(sample.samples, pcm)
                    level.process(pcm)
                    if (micRequest() == mic && UsbDictation.valid(sample, mic)) {
                        out.writeByte(1)
                        out.write(pcm)
                        if (!UsbDictation.sendingAudio) UsbDictation.progress(sample.ticket, true)
                        UsbDictation.level(mic, pcm)
                    }
                } else Thread.sleep(4)
                frames.poll()?.let { frame ->
                    try {
                        if (videoRequested() && visible() && now() - videoLive >= 65) {
                            jpeg.reset()
                            val image = YuvImage(frame.data, ImageFormat.NV21, frame.width, frame.height, null)
                            if (image.compressToJpeg(Rect(0,0,frame.width,frame.height), 70, jpeg) &&
                                videoRequested() && visible() && jpeg.size() in 1..524288) {
                                out.writeByte(2)
                                out.writeInt(frame.rotation)
                                out.writeInt(jpeg.size())
                                jpeg.writeTo(out)
                                videoLive = now()
                            }
                        }
                    } finally { ui.post { frame.recycle() } }
                }
            }
        } finally {
            synchronized(this) {
                if (peer === socket) {
                    peer = null
                    demand.update(0, now())
                    videoLive = -10000L
                    UsbDictation.refresh()
                    frames.poll()?.let { frame -> ui.post { frame.recycle() } }
                }
            }
        }
    }
}
