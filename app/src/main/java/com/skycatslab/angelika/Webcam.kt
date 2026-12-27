@file:Suppress("DEPRECATION")
package com.skycatslab.angelika

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Only the visible preview owns Camera. Audio is held separately from Vosk. */
internal object Webcam {
    val active = mutableStateOf(false)
    val waiting = mutableStateOf(false)
    val connected = mutableStateOf(false)
    val overlay = mutableStateOf(false)
    const val IDLE = "Не используется на ПК"
    val message = mutableStateOf(IDLE)
    val audio = mutableStateOf(false)
    val automatic = mutableStateOf(false)
    var service: CassandraListeningService? = null
    private val control = WebcamControl()
    private var errorUntil = 0L
    private val main = Handler(Looper.getMainLooper())
    private var owner: FrontPreview? = null
    private var session: Session? = null
    private var nativeSession = false
    var wifiSession = false
        private set
    val wifiReady = mutableStateOf(false)
    private var usb = UsbDemand.OFF
    val companion = mutableStateOf(false)
    private var transportTick: Runnable? = null
    private var lastUiPoll = 0L

    // Keep only the authenticated USB transport alive while the clock is hidden.
    // The timer never calls set(), starts a preview or renews the media lease.
    private fun keepCompanion(context: Context) {
        if (transportTick != null || !KernelWebcam.paired) return
        val app = context.applicationContext
        val task = object : Runnable {
            override fun run() {
                if (transportTick !== this) return
                if (ExitControl.isStopped(app)) { shutdownUsb(); return }
                if (local == null) {
                    val visible = MainActivity.canShowUsbPreview()
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (needsUsbKeepAlive(lastUiPoll, now, visible)) {
                        if (!visible && (nativeSession || waiting.value || pcVisible || UsbDictation.ready.value))
                            pauseMedia()
                        // A delayed UI frame is not a focus loss. Only the UI can
                        // renew media. The watchdog takes over after lease expiry.
                        transport(app, false)
                    }
                }
                main.postDelayed(this, 250L)
            }
        }
        transportTick = task
        main.postDelayed(task, 250L)
    }

    private fun transport(context: Context, foreground: Boolean): UsbDemand {
        val cable = context.registerReceiver(null, android.content.IntentFilter(
            "android.hardware.usb.action.USB_STATE"))?.getBooleanExtra("connected", false) == true
        KernelWebcam.micPaused = ExitControl.micPaused(context)
        val state = KernelWebcam.poll(cable, !cable && usbPower(context), context.cacheDir, foreground)
        WifiMedia.focus(!cable && local == null && !KernelWebcam.busy && !state.linked &&
            !overlay.value && !waiting.value && !ExitControl.isStopped(context), foreground)
        wifiReady.value = WifiMedia.available()
        if (local == null && KernelWebcam.paired) {
            if (WifiMedia.micKey() != 0 || WifiMedia.videoRequested()) {
                syncPcMic(true, foreground)
                return state
            }
            // Keep the reservation through brief status gaps and while the UI is hidden.
            syncPcMic(state.linked || pcReserved && KernelWebcam.busy,
                foreground && state.linked && state.id == 0 && !overlay.value && !waiting.value)
        }
        return state
    }

    var pcReserved = false
        private set
    var pcVisible = false
        private set

    fun syncPcMic(reserved: Boolean, visible: Boolean) {
        pcReserved = reserved
        pcVisible = reserved && visible
        // The UVC + audio path needs its own live media lease.
        service?.syncPcMic()
    }

    fun pauseMedia() {
        WifiMedia.focus(false, false)
        KernelWebcam.revokeMedia()
        syncPcMic(pcReserved, false)
        if (local != null || !KernelWebcam.paired || transportTick == null) {
            leaveUsb()
            return
        }
        stop(temporary = true)
        lastUiPoll = 0L
        usb = UsbDemand.OFF
        companion.value = false
    }

    fun shutdownUsb() {
        WifiMedia.focus(false, false)
        transportTick?.let { main.removeCallbacks(it) }
        transportTick = null
        leaveUsb()
    }
    private var previewUntil = 0L
    private var firstLiveUntil = 0L

    fun leaveUsb(byUser: Boolean = false) {
        if (KernelWebcam.selected) KernelWebcam.leave(byUser)
        syncPcMic(false, false)
        stop()
        companion.value = false
        usb = UsbDemand.OFF
    }
    private var local: LocalUsb? = null
    val videoOnly get() = local == LocalUsb.VIDEO || (wifiSession && !UsbDictation.active.value)
    private var openingUntil = 0L
    private var pauseToken: Long? = null
    private var pauseDeadline = 0L
    private var chooserSeen = false

    // MIUI shows its USB chooser over a still-visible task at the first bind.
    // Keep only the watchdog alive. Never send media while the task is paused.
    fun pauseForUsb(): Boolean {
        if (local == null || openingUntil != 0L || pauseToken != null) return false
        val token = KernelWebcam.beginUsbPause() ?: return false
        pauseToken = token
        chooserSeen = false
        pauseDeadline = android.os.SystemClock.elapsedRealtime() + 3000
        KernelWebcam.holdUsbPause(token)
        pauseTile()
        fun hold() {
            if (pauseToken != token) return
            if (android.os.SystemClock.elapsedRealtime() >= pauseDeadline || !KernelWebcam.holdUsbPause(token)) {
                stop()
                return
            }
            main.postDelayed({ hold() }, 180)
        }
        hold()
        checkChooser(token, 3)
        return true
    }

    private fun checkChooser(token: Long, remaining: Int) {
        fun valid() = pauseToken == token && !chooserSeen && !MainActivity.clockInForeground() &&
            android.os.SystemClock.elapsedRealtime() < pauseDeadline && KernelWebcam.busy
        main.postDelayed({
            if (!valid()) return@postDelayed
            thread(name = "LindaUsbChooser") {
                val match = LocalUsb.chooserFocused()
                val checked = android.os.SystemClock.elapsedRealtime()
                main.post {
                    if (!valid()) return@post
                    if (match && android.os.SystemClock.elapsedRealtime() - checked < 200) {
                        chooserSeen = true
                        android.util.Log.i("LindaUSB", "MIUI USB chooser")
                        MainActivity.restoreClockTask()
                    } else if (remaining > 1) checkChooser(token, remaining - 1)
                }
            }
        }, 220)
    }

    fun hidden() { if (pauseToken != null) stop() }
    var rear = false
        private set

    fun startLocal(context: Context, mode: LocalUsb, back: Boolean) {
        if (UsbDictation.active.value) return
        if (!KernelWebcam.selected || active.value || waiting.value || overlay.value ||
            !MainActivity.clockInForeground() || ExitControl.isStopped(context)) return
        if (KernelWebcam.busy || ChatGptBridge.backgroundSessionActive(context) ||
            (service == null && !ExitControl.micPaused(context)) || service?.suspendForWebcam() == false) {
            message.value = "Линда занята"
            errorUntil = System.currentTimeMillis() / 1000 + 3
            return
        }
        local = mode
        openingUntil = android.os.SystemClock.elapsedRealtime() + 10000
        rear = back
        nativeSession = true
        control.begin(true)
        active.value = true
    }

    private fun linked(context: Context, now: Long): Boolean {
        if (KernelWebcam.selected) return usb.linked
        val stamp = runCatching { File(context.cacheDir, "webcam.status").readText()
            .substringBefore(' ').toLongOrNull() }.getOrNull()
        return stamp != null && stamp in (now - 10)..(now + 2)
    }

    private fun usbPower(context: Context) = context.registerReceiver(null,
        android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        ?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED,0) == android.os.BatteryManager.BATTERY_PLUGGED_USB

    private fun unavailable(context: Context): String {
        val usb = context.registerReceiver(null, android.content.IntentFilter("android.hardware.usb.action.USB_STATE"))
        return if (usb?.getBooleanExtra("connected", false) == false) "Подключите USB" else "Нет связи с ПК"
    }

    fun audioChanged() {
        if (local != null || lastUiPoll == 0L || !MainActivity.canShowUsbPreview()) return
        service?.let { poll(it) }
    }

    fun startGuest(context: Context) {
        if (!KernelWebcam.paired || !MainActivity.clockInForeground() || ExitControl.isStopped(context) ||
            active.value || waiting.value || overlay.value || KernelWebcam.busy || UsbDictation.active.value) return
        keepCompanion(context)
        if (KernelWebcam.startLocal(context.cacheDir,LocalUsb.CALL,onDemand=true))
            message.value = "Подключение…"
    }

    fun poll(context: Context) {
        if (!MainActivity.clockInForeground() || ExitControl.isStopped(context)) return
        val now = System.currentTimeMillis() / 1000
        if (local != null && openingUntil != 0L) {
            if (android.os.SystemClock.elapsedRealtime() >= openingUntil) stop("Камера не отвечает")
            return
        }
        val line = if (KernelWebcam.selected) {
            keepCompanion(context)
            lastUiPoll = android.os.SystemClock.elapsedRealtime()
            if (local == null && KernelWebcam.paired && !MainActivity.canShowUsbPreview()) {
                pauseMedia()
                transport(context, false)
                return
            }
            usb = transport(context, true)
            companion.value = local == null && KernelWebcam.paired && usb.linked
            if (wifiSession && !WifiMedia.videoRequested()) stop()
            if (WifiMedia.videoRequested() && !nativeSession && local == null) {
                if (!wifiSession && !active.value && !ChatGptBridge.backgroundSessionActive(context) &&
                    !ChatGptBridge.voiceLaunchRequested(context) && !CassandraState.isTalking.value &&
                    !CassandraState.alarmRinging.value && !CassandraState.jarvisBusy.value &&
                    (UsbDictation.ready.value || ExitControl.micPaused(context))) {
                    wifiSession = true
                    active.value = true
                    automatic.value = true
                    owner?.stream(true)
                }
                if (wifiSession) {
                    connected.value = WifiMedia.videoConnected()
                    audio.value = UsbDictation.sendingAudio
                }
                return
            }
            if (local != null) {
                if (!KernelWebcam.busy) stop(KernelWebcam.localError ?: IDLE)
                else {
                    connected.value = usb.video
                    audio.value = usb.sound
                }
                return
            }
            if (waiting.value && !usb.linked) { stop(unavailable(context)); return }
            if (nativeSession) {
                if (!usb.linked) { stop(unavailable(context), temporary = true); return }
                val tick = android.os.SystemClock.elapsedRealtime()
                if (previewUntil != 0L && usb.id == 0) {
                    if (tick >= previewUntil) stop()
                    return
                }
                previewUntil = 0L
                if (usb.video || usb.id == 0) firstLiveUntil = 0L
                else if (firstLiveUntil == 0L) firstLiveUntil = tick + 8000
                else if (tick >= firstLiveUntil) { stop("Камера не отвечает"); return }
                if (control.manual && usb.id == 0) {
                    stop(keepManual = true)
                    return
                }
                connected.value = usb.video
                audio.value = usb.sound
            }
            if (usb.id > 0) "$now " + KernelWebcam.sessionKey(usb.id) else null
        } else runCatching { File(context.cacheDir, "webcam.status").readText() }.getOrNull()
        val action = control.poll(line, now, active.value)
        if (waiting.value) {
            if (usb.id > 0 && now >= errorUntil) set(context, true)
            return
        }
        when (action) {
            WebcamControl.Action.START -> if (now >= errorUntil) set(context, true, true)
            WebcamControl.Action.STOP -> stop(temporary = true)
            WebcamControl.Action.NONE -> if (!active.value && now >= errorUntil) {
                message.value = when {
                    WifiMedia.available() -> if (UsbDictation.active.value) "Микрофон на ПК" else "По запросу ПК"
                    UsbDictation.active.value -> if (usb.sound) "Звук на ПК" else "ПК запросил звук"
                    companion.value && KernelWebcam.guest -> "USB · Готово"
                    companion.value -> "Jarvis · Готово"
                    KernelWebcam.paired && KernelWebcam.busy -> "Подключение…"
                    linked(context, now) -> IDLE
                    else -> unavailable(context)
                }
            }
        }
    }

    fun set(context: Context, enable: Boolean, fromPc: Boolean = false): String {
        if (!enable) {
            stop(byUser = true)
            return "Веб-камера выключена"
        }
        if (BuildConfig.USB_VIDEO_TEST) return "Выберите тест на телефоне"
        if (UsbDictation.active.value) return "Микрофон используется по USB"
        if (active.value) return if (connected.value) "Веб-камера включена" else "Подключаю веб-камеру"
        if (!MainActivity.clockInForeground() || overlay.value || ExitControl.isStopped(context) ||
            (KernelWebcam.paired && local == null && !MainActivity.canShowUsbPreview()))
            return "Откройте Линду"
        if (!linked(context, System.currentTimeMillis() / 1000)) {
            if (!fromPc && KernelWebcam.selected) KernelWebcam.retry(usbPower(context))
            message.value = unavailable(context)
            return "Нет связи с компьютером по USB"
        }
        if (KernelWebcam.selected && !companion.value && !fromPc && usb.id == 0) {
            control.begin(true)
            waiting.value = true
            message.value = "Ожидание · Стоп"
            return "Ожидаю запрос камеры от ПК"
        }
        if (ChatGptBridge.backgroundSessionActive(context) ||
            (service == null && !ExitControl.micPaused(context)) || service?.suspendForWebcam() == false) {
            message.value = "Микрофон занят"
            errorUntil = System.currentTimeMillis() / 1000 + 2
            return message.value
        }
        waiting.value = false
        // On the paired laptop a tap starts the same front preview as a host request.
        // No media can leave the phone until the host actually requests a stream.
        previewUntil = if (companion.value && !fromPc && usb.id == 0)
            android.os.SystemClock.elapsedRealtime() + 30000 else 0L
        control.begin(!fromPc && !companion.value)
        automatic.value = fromPc
        nativeSession = KernelWebcam.selected
        if (nativeSession) KernelWebcam.enable(true)
        else session = Session(File(context.cacheDir, "webcam.request"))
        active.value = true
        owner?.stream(true)
        session?.let { next -> thread(name = "LindaWebcam") { next.run() } }
        return "Подключаю веб-камеру"
    }

    fun stop(reason: String = IDLE, keepManual: Boolean = false, temporary: Boolean = false,
             byUser: Boolean = false) {
        if (wifiSession) {
            if (byUser || reason != IDLE) WifiMedia.stop(2)
            wifiSession = false
            active.value = false
            connected.value = false
            automatic.value = false
            audio.value = false
            message.value = reason
            if (owner?.tile == true) pauseTile() else owner?.stream(false)
            return
        }
        if (byUser) KernelWebcam.stopAudio()
        val pausePaired = temporary && nativeSession && local == null && KernelWebcam.paired
        val requested = if (byUser && local == null) KernelWebcam.lastPairedRequest() else null
        previewUntil = 0L
        firstLiveUntil = 0L
        if (local != null) {
            KernelWebcam.leave()
            local = null
            openingUntil = 0L
            pauseToken = null
            chooserSeen = false
            rear = false
            usb = UsbDemand.OFF
        }
        if (session == null && !nativeSession && !waiting.value) {
            if (byUser && KernelWebcam.paired)
                control.stop(System.currentTimeMillis() / 1000, requestedSession = requested)
            return
        }
        val wasActive = active.value
        waiting.value = keepManual
        if (nativeSession) KernelWebcam.enable(false)
        nativeSession = false
        if (!keepManual) control.stop(System.currentTimeMillis() / 1000, pausePaired, requested)
        session?.cancel()
        session = null
        active.value = false
        connected.value = false
        audio.value = false
        automatic.value = false
        errorUntil = if (reason == IDLE) 0 else System.currentTimeMillis() / 1000 + 3
        message.value = if (keepManual) "Ожидание · Стоп" else reason
        if (owner?.tile == true) pauseTile() else owner?.stream(false)
        if (wasActive) service?.restoreAfterWebcam()
    }

    fun pauseTile() {
        owner?.takeIf { it.tile }?.close()
    }

    fun claim(view: FrontPreview): Boolean {
        if (!view.tile && (active.value || waiting.value)) stop()
        if (view.tile && (!active.value || overlay.value || !MainActivity.clockInForeground())) return false
        if (owner !== view) owner?.close()
        owner = view
        overlay.value = !view.tile
        return true
    }

    fun release(view: FrontPreview) {
        if (owner !== view) return
        owner = null
        overlay.value = false
        session?.discard()
        if (view.tile && local != null && pauseToken == null) stop()
    }

    fun offer(view: FrontPreview, frame: Frame) {
        val token = pauseToken
        if (token != null) {
            if (owner !== view || !view.tile || !chooserSeen || !MainActivity.clockInForeground() ||
                !view.hasWindowFocus() || android.os.SystemClock.elapsedRealtime() >= pauseDeadline ||
                !KernelWebcam.holdUsbPause(token)) {
                frame.recycle()
                return
            }
            pauseToken = null
            KernelWebcam.enable(true)
            android.util.Log.i("LindaUSB", "fresh frame after MIUI")
        }
        // Consume this choice once, after Camera.open and the first actual NV21 buffer.
        val mode = local
        if (mode != null && openingUntil != 0L && owner === view && view.tile) {
            val context = view.context
            val valid = MainActivity.clockInForeground() && !ExitControl.isStopped(context) &&
                android.os.SystemClock.elapsedRealtime() < openingUntil
            openingUntil = 0
            if (!valid || !KernelWebcam.startLocal(context.cacheDir, mode)) {
                frame.recycle()
                main.post { if (owner === view && local == mode) stop("USB недоступен") }
                return
            }
            android.util.Log.i("LindaUSB", "first frame rear=$rear mode=$mode")
            KernelWebcam.enable(true)
        }
        if (owner !== view || !(if (wifiSession) WifiMedia.offer(frame)
            else if (nativeSession) KernelWebcam.offer(frame)
            else session?.offer(frame) == true)) frame.recycle()
    }

    class Frame(val data: ByteArray, val width: Int, val height: Int, val rotation: Int,
                val recycle: () -> Unit)

    private class Session(val request: File) {
        private val frames = ArrayBlockingQueue<Frame>(1)
        private val secret = UUID.randomUUID().toString().replace("-", "")
        @Volatile private var closed = false
        @Volatile private var authenticated = false
        @Volatile private var server: ServerSocket? = null
        @Volatile private var peer: Socket? = null
        @Volatile private var microphone: Socket? = null
        private val audioLock = Any()
        private var recorder: AudioRecord? = null

        private fun releaseAudio() = synchronized(audioLock) {
            recorder?.let {
                runCatching { it.stop() }
                it.release()
            }
            recorder = null
        }

        private fun serveAudio(listener: ServerSocket) {
            try {
                listener.soTimeout = 12000
                listener.accept().use { socket ->
                    microphone = socket
                    if (closed) return
                    socket.soTimeout = 2500
                    socket.tcpNoDelay = true
                    val key = ByteArray(33)
                    DataInputStream(socket.getInputStream()).readFully(key)
                    if (!key.contentEquals((secret + "M").toByteArray())) return
                    val input = synchronized(audioLock) {
                        if (closed) return
                        val mono = AudioFormat.CHANNEL_IN_MONO
                        val pcm = AudioFormat.ENCODING_PCM_16BIT
                        AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 48000, mono, pcm,
                            maxOf(7680, AudioRecord.getMinBufferSize(48000, mono, pcm) * 2)).also {
                            recorder = it
                            it.startRecording()
                        }
                    }
                    val data = ByteArray(1920)
                    val output = socket.getOutputStream()
                    var first = true
                    while (!closed) {
                        val read = input.read(data, 0, data.size)
                        if (read <= 0 || closed) break
                        output.write(data, 0, read)
                        if (first) {
                            if (socket.getInputStream().read() != '+'.code) break
                            main.post { if (session === this) audio.value = true }
                            first = false
                        }
                    }
                }
            } catch (_: Exception) {
                // A missing audio endpoint must not prevent a video-only session.
            } finally {
                releaseAudio()
                runCatching { listener.close() }
                main.post { if (session === this) audio.value = false }
            }
        }

        fun offer(frame: Frame) = authenticated && !closed && frames.offer(frame)
        fun discard() { frames.poll()?.recycle?.invoke() }

        fun cancel() {
            closed = true
            discard()
            request.delete()
            runCatching { peer?.close() }
            runCatching { microphone?.close() }
            runCatching { server?.close() }
            releaseAudio()
        }

        fun run() {
            var reason = "Нет ответа от ПК"
            try {
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                    server = listener
                    listener.soTimeout = 25000
                    main.post {
                        if (session === this) {
                            runCatching { request.writeText("CAM ${listener.localPort} $secret") }
                                .onFailure { stop("Ошибка подключения") }
                        }
                    }
                    if (closed) return
                    listener.accept().use { socket ->
                        peer = socket
                        if (closed) return
                        socket.soTimeout = 4000
                        socket.tcpNoDelay = true
                        val input = DataInputStream(socket.getInputStream())
                        val key = ByteArray(32)
                        input.readFully(key)
                        if (!key.contentEquals(secret.toByteArray())) return
                        authenticated = true
                        thread(name = "RedmiAudio") { serveAudio(listener) }
                        main.post { if (session === this) request.delete() }
                        val output = DataOutputStream(socket.getOutputStream())
                        var first = true
                        while (!closed) {
                            val frame = frames.poll(10, TimeUnit.SECONDS) ?: break
                            try {
                                if (closed) break
                                val timeout = Runnable { if (session === this) stop("Связь прервана") }
                                main.postDelayed(timeout, 5000)
                                output.writeInt(frame.width)
                                output.writeInt(frame.height)
                                output.writeInt(frame.rotation)
                                output.write(frame.data)
                                if (input.read() != '+'.code) break
                                main.removeCallbacks(timeout)
                                if (first) {
                                    main.post {
                                        if (session === this) {
                                            connected.value = true
                                            owner?.refreshCaption()
                                        }
                                    }
                                    first = false
                                }
                            } finally {
                                main.post { frame.recycle() }
                            }
                        }
                    }
                }
            } catch (_: java.io.IOException) {
                reason = "Связь прервана"
            } finally {
                main.post { if (session === this) stop(reason) }
            }
        }
    }
}
