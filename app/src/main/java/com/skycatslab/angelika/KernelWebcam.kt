package com.skycatslab.angelika

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.DataOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Only a boot-provided helper can access V4L2 and ALSA. No media files or TCP. */
internal object KernelWebcam {
    val selected by lazy { android.system.Os.uname().release == "4.9.190-perf-lindalab" }
    private val ui = Handler(Looper.getMainLooper())
    private val frames = ArrayBlockingQueue<Webcam.Frame>(1)
    @Volatile private var lease = 0L
    @Volatile private var mediaLease = 0L
    @Volatile private var attached = false
    @Volatile private var cancelled = false
    @Volatile private var demand = UsbDemand.OFF
    @Volatile private var running = false
    @Volatile private var enabled = false
    @Volatile private var revision = 0
    @Volatile private var stamp = 0L
    private val attachment = UsbAttachment()
    val paired get() = selected && !BuildConfig.USB_VIDEO_TEST && BuildConfig.JARVIS_MODULUS.isNotEmpty()
    @Volatile private var epoch = 0L
    private var manualUsb = false
    fun sessionKey(id: Int) = ((epoch shl 32) or id.toLong()).toString(16).padStart(16,'0')
    fun retry(usbPower: Boolean) {
        if (!running && !enabled) {
            attachment.retry()
            manualUsb = usbPower
        }
    }
    val busy get() = running
    @Volatile private var switchUntil = 0L
    @Volatile private var requested = false
    @Volatile private var lastDemandKey: String? = null
    @Volatile private var blockedAudio = 0
    @Volatile var guest = false
        private set
    fun stopAudio() {
        WifiMedia.stop(1)
        blockedAudio = demand.audioId
        UsbDictation.refresh()
        Webcam.audioChanged()
    }
    @Volatile var micPaused = true
    // During Voice the media lease may be absent. This grants no audio.
    fun micBaseline() = epoch to (WifiMedia.micKey().takeIf { it != 0 } ?: demand.audioId)

    fun signedLinkLive() = paired && running && !cancelled && !guest && demand.linked &&
        now() - stamp in 0..400

    private val standby = UsbStandby()
    internal fun mayLaunch(window: UsbStandby.Window?) =
        if (window == null) !signedLinkLive() && liveMicKey() == null
        else idleWindow() === window

    internal fun idleWindow(capturing: Boolean = false): UsbStandby.Window? {
        val window = standby.current ?: return null
        if (window.epoch != epoch || micPaused || enabled || !signedLinkLive() ||
            demand.id != 0 || demand.audioId != 0 || capturing && now() - mediaLease !in 0..900) return null
        return window.takeIf { it === standby.current }
    }

    fun liveMicKey(): Pair<Long, Int>? {
        WifiMedia.micKey().takeIf { it != 0 && !running && paired }?.let { return epoch to it }
        val state = demand
        if (!paired || !running || cancelled || micPaused || !state.linked ||
            !audioAllowed(state.audioId) || now() - stamp !in 0..400) return null
        return epoch to state.audioId
    }

    fun micRequest(): Int {
        if (!running && paired && !micPaused) return WifiMedia.micRequest()
        val state = demand
        val t = now()
        return state.micRequestId(!micPaused && running && !cancelled && !enabled && paired &&
            audioAllowed(state.audioId), t-mediaLease, t-stamp)
    }
    fun revokeMedia() {
        mediaLease = 0L
        UsbDictation.refresh()
    }
    fun audioAllowed(id: Int) = id > 0 && id != blockedAudio
    fun lastPairedRequest(): String? =
        if (running && !cancelled && paired) lastDemandKey else null
    fun beginUsbPause(): Long? {
        enable(false)
        if (!running || cancelled || requested || now() >= switchUntil) return null
        switchUntil = 0L
        return epoch
    }
    fun holdUsbPause(token: Long): Boolean {
        if (!running || cancelled || enabled || epoch != token) return false
        lease = now()
        return true
    }
    @Volatile var localError: String? = null
        private set
    fun startLocal(cache: java.io.File, mode: LocalUsb, onDemand: Boolean = false): Boolean {
        if (running || enabled || (BuildConfig.USB_VIDEO_TEST && mode != LocalUsb.VIDEO)) return false
        if (onDemand && mode != LocalUsb.CALL) return false
        guest = onDemand
        blockedAudio = 0
        attachment.started()
        cancelled = false
        epoch++
        demand = UsbDemand.OFF
        stamp = 0
        lease = now()
        mediaLease = lease
        running = true
        localError = null
        switchUntil = 0L
        requested = false
        lastDemandKey = null
        thread(name="LindaLocalUSB") { pump(cache, mode) }
        return true
    }
    fun leave(byUser: Boolean = false) {
        if (byUser) attachment.started() else attachment.leave()
        cancelled = true
        manualUsb = false
        attached = false
        lease = 0
        mediaLease = 0
    }
    private val micMeter = UsbMicMeter()
    fun usbMicDb(): Int? {
        val t = now()
        if (!running || !enabled || cancelled || t-lease > 900 || t-stamp > 400) return null
        return micMeter.read(revision, demand, t)
    }

    private val micLock = Any()
    private var recorder: AudioRecord? = null
    private fun releaseMic() = synchronized(micLock) {
        recorder?.let { runCatching { it.stop() }; it.release() }
        recorder = null
    }
    private fun now() = SystemClock.elapsedRealtime()

    fun poll(cable: Boolean, usbPower: Boolean, cache: java.io.File, foreground: Boolean): UsbDemand {
        // An unbound controller may lack USB_STATE. Power alone never initiates a switch.
        if (!usbPower) manualUsb = false
        attached = cable || manualUsb
        val previous = lease
        lease = now()
        if (foreground) mediaLease = lease else revokeMedia()
        val busyNow = running
        if (busyNow && !cancelled && paired && previous > 0 && lease - previous > 900)
            android.util.Log.i("LindaUSB", "USB poll gapMs=${lease - previous} foreground=$foreground")
        val pipeAt = if (paired && !busyNow) DeskPipe.receivedAt() else 0L
        val fromPipe = pipeAt > 0 && lease - pipeAt in 0..8000L
        val status = if (!paired || busyNow) 0L else if (fromPipe) pipeAt
            else java.io.File(cache, "desk.status").lastModified()
        val eligible = attachment.eligible(lease, attached, usbPower, busyNow,
            busyNow && !cancelled && demand.linked, status)
        // A recent status is only a wake-up hint. Both signatures are mandatory.
        if (!BuildConfig.USB_VIDEO_TEST && eligible &&
            (manualUsb || paired && (fromPipe || status > 0 && System.currentTimeMillis() - status in 0..8000L))) {
            attachment.started()
            cancelled = false
            epoch++
            demand = UsbDemand.OFF
            stamp = 0
            requested = false
            lastDemandKey = null
            blockedAudio = 0
            guest = false
            switchUntil = 0L
            running = true
            thread(name="LindaUvc") { pump(cache) }
        }
        return if (running && !cancelled && now()-stamp < 700) demand else UsbDemand.OFF
    }

    fun enable(on: Boolean) {
        enabled = on
        revision++
        if (!on) {
            releaseMic()
            frames.poll()?.recycle?.invoke()
        }
    }

    fun offer(frame: Webcam.Frame) = enabled && demand.id != 0 && frames.offer(frame)

    private fun openMic(): AudioRecord? = runCatching {
        val mono = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val r = AudioRecord(MediaRecorder.AudioSource.MIC,48000,mono,pcm,
            maxOf(7680,AudioRecord.getMinBufferSize(48000,mono,pcm)*2))
        try {
            r.startRecording()
            check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            r
        } catch (e: Exception) { r.release(); null }
    }.getOrNull()

    private fun pump(cache: java.io.File, local: LocalUsb? = null) {
        var process: Process? = null
        val receivedReady = AtomicBoolean(false)
        var stateAudioId = 0
        var triedId = 0
        try {
            // Only a verified root-owned bundle or the original boot binaries.
            val ownEpoch = epoch
            // Camera.open and Activity resume can stall the main thread. They must
            // not tear down the signed USB profile. Media still expires at 900 ms.
            val linkTimeout = if (local == null && paired || guest) 12000L else 900L
            fun linkAlive() = !cancelled && ownEpoch == epoch && now()-lease <= linkTimeout
            val proof = if (local != null) null else JarvisProof(cache, BuildConfig.JARVIS_MODULUS, ::now)
            val ready = java.util.concurrent.atomic.AtomicReference<Char>()
            val verified = AtomicBoolean(false)
            val verifying = AtomicBoolean(false)
            val ended = AtomicBoolean(false)
            val command = when {
                guest -> UsbAudioBundle.command(true)
                local != null -> local.command
                paired -> UsbAudioBundle.command(false)
                else -> "exec \"\$(magisk --path)/linda-guardian\""
            }
            val p = ProcessBuilder("su","-c",command)
                .redirectError(ProcessBuilder.Redirect.to(java.io.File("/dev/null"))).start()
            process = p
            val reader = thread(name="LindaUvcStatus") {
                try {
                    p.inputStream.bufferedReader().use { input ->
                        fun valid() = !ended.get() && linkAlive()
                        val line = input.readLine()
                        if (line?.startsWith("READY ") == true) receivedReady.set(true)
                        val grant = (if (local != null) local.grant(line)
                            else proof?.grant(line) { valid() && attached }) ?: return@use
                        android.util.Log.i("LindaUSB", "ready " + (local?.name ?: "companion"))
                        val adb = grant == 'D'
                        ready.set(grant)
                        var reportedAudio = 0
                        input.lineSequence().forEach {
                            if (ownEpoch != epoch || cancelled) return@use
                            if (it == "PROVE") {
                                check(adb && verifying.compareAndSet(false,true))
                                thread(name="LindaJarvisProof") {
                                    try {
                                        var first = true
                                        while (valid() && proof!!.ask(false, 16000,
                                                if (DeskPipe.duplex()) DeskPipe.proof else null, ::valid)) {
                                            if (first) android.util.Log.i("LindaUSB", "companion verified")
                                            first = false
                                            verified.set(true)
                                            Thread.sleep(5000)
                                        }
                                    } catch (_: Exception) {
                                        // Cache unavailable or proof thread interrupted. Revoke the session.
                                    } finally {
                                        if (!ended.get() && linkAlive()) android.util.Log.w("LindaUSB", "companion proof expired")
                                        ended.set(true)
                                    }
                                }
                                return@forEach
                            }
                            demand = UsbDemand.parse(it).also { state ->
                                // The UI can be hidden when the laptop replaces a stream.
                                // A stop command must veto the most recent signed request.
                                if (local == null && paired && state.linked && state.id > 0 && state.id != demand.id)
                                    lastDemandKey = sessionKey(state.id)
                                if (state.id != 0) requested = true
                                if (local == LocalUsb.VIDEO) check(!state.mic && !state.sound)
                            }
                            val receivedAt = now()
                            standby.update(ownEpoch, demand, receivedAt - stamp)
                            stamp = receivedAt
                            UsbDictation.refresh()
                            val currentAudio = if (demand.micOnly) demand.audioId else 0
                            if (currentAudio != reportedAudio) {
                                android.util.Log.i("LindaUSB", "USB audio request id=$currentAudio")
                                reportedAudio = currentAudio
                                ui.post {
                                    if (ownEpoch == epoch && !cancelled) {
                                        if (currentAudio > 0) ChatGptUiMonitor.pcAudioRequested()
                                        Webcam.audioChanged()
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) { /* revoke on protocol failure */ }
                finally { ended.set(true) }
            }
            val video = ByteArray(320*240*2)
            val pcm = ByteArray(960)
            var spoken: UsbMicRoute.Ticket? = null
            var moving = false
            var lastMeter = 0L
            var resample = UsbUpsampler()
            val speechLevel = UsbCallLevel()
            val level = if (local == LocalUsb.CALL || local == null && paired) UsbCallLevel() else null
            val meter = if (level != null && BuildConfig.DEBUG) UsbLevelCheck.once(cache) else null
            var retriedMic = false
            var have = 0
            var beat = 0L
            var rev = -1
            var id = 0
            DataOutputStream(p.outputStream).use { out ->
                fun packet(tag: Char, bytes: ByteArray) {
                    if (cancelled || !enabled || revision != rev || now()-mediaLease > 900 || now()-stamp > 400 ||
                        demand.id != id || id == 0 || (tag == 'A' && (micPaused || local == LocalUsb.VIDEO || !demand.mic ||
                            demand.audioId != stateAudioId || (stateAudioId > 0 && !audioAllowed(stateAudioId))))) return
                    out.writeByte(tag.code)
                    out.writeInt(Integer.reverseBytes(id))
                    out.write(bytes)
                    out.flush()
                    if (tag == 'A') micMeter.sent(bytes, rev, id, now())
                }
                val deadline = now()+24000
                while (ready.get()==null && now()<deadline && !ended.get() && linkAlive()) Thread.sleep(20)
                if (ready.get()==null || ended.get() || !linkAlive() || (local == null && !attached)) return@use
                if (local != null) switchUntil = now() + 8000
                out.writeByte(ready.get().code)
                out.flush()
                while (!ended.get() && linkAlive()) {
                    val t = now()
                    val state = demand
                    val allowed = enabled && t-mediaLease <= 900 && t-stamp <= 400
                    val next = if (allowed) state.id else 0
                    if (rev != revision || id != next) {
                        micMeter.reset()
                        releaseMic(); have=0; triedId=0
                        level?.reset()
                        retriedMic=false
                        out.writeByte('S'.code); out.flush()
                        rev = revision; id = next
                    }
                    val renewed = verified.getAndSet(false)
                    if (renewed || t - beat >= 250) {
                        if (ended.get() || !linkAlive()) break
                        UsbHeartbeat.send(out, renewed)
                        val sent = now()
                        if (beat != 0L && sent - beat > 700)
                            android.util.Log.w("LindaUSB", "heartbeat gapMs=${sent - beat}")
                        beat = sent
                    }
                    frames.poll()?.let { frame ->
                        try {
                            if (id != 0) {
                                UsbFrame.convert(frame.data,frame.width,frame.height,frame.rotation,video)
                                packet('V',video)
                            }
                        } finally { ui.post { frame.recycle() } }
                    }
                    if (spoken != null && (spoken !== UsbDictation.ticket || micRequest() == 0)) {
                        UsbDictation.progress(spoken, false)
                        moving = false
                        spoken = null
                        if (!enabled) { out.writeByte('S'.code); out.flush() }
                    }
                    if (state.micOnly && audioAllowed(state.audioId) && !enabled &&
                        (guest || local == null && paired) && t-mediaLease <= 900 && t-stamp <= 400) {
                        UsbDictation.take(state.audioId)?.let { sample ->
                            val first = spoken !== sample.ticket
                            if (first) {
                                resample = UsbUpsampler()
                                speechLevel.reset()
                            }
                            resample.convert(sample.samples,pcm)
                            speechLevel.process(pcm)
                            if (UsbDictation.valid(sample,state.audioId) && micRequest() == state.audioId) {
                                out.writeByte('M'.code)
                                out.writeInt(Integer.reverseBytes(state.audioId))
                                out.write(pcm)
                                out.flush()
                                if (first) {
                                    spoken = sample.ticket
                                    android.util.Log.i("LindaUSB", "USB first fresh block sent")
                                } else if (moving != state.sound) {
                                    // Native ALSA hw_ptr has advanced for this live request.
                                    moving = state.sound
                                    UsbDictation.progress(sample.ticket, moving)
                                    if (moving) android.util.Log.i("LindaUSB", "USB PCM running")
                                }
                                if (now() - lastMeter >= 80) {
                                    lastMeter = now()
                                    if (state.sound) UsbDictation.level(state.audioId,pcm)
                                    else CassandraState.micInputLevel.floatValue = 0f
                                }
                            }
                        }
                    }
                    if (stateAudioId != state.audioId) {
                        stateAudioId = state.audioId
                        releaseMic(); have=0; triedId=0
                        level?.reset()
                    }
                    if (!micPaused && !BuildConfig.USB_VIDEO_TEST && local != LocalUsb.VIDEO && id != 0 && state.mic &&
                        (state.audioId == 0 || audioAllowed(state.audioId))) {
                        synchronized(micLock) {
                            if (!micPaused && enabled && !cancelled && now()-mediaLease <= 900 && revision==rev && demand.id==id && demand.mic) {
                                if (triedId != id) { triedId=id; recorder=openMic() }
                                recorder?.let {
                                    val n=it.read(pcm,have,pcm.size-have,AudioRecord.READ_NON_BLOCKING)
                                    if (n<0) {
                                        micMeter.reset()
                                        releaseMic()
                                        have=0
                                        level?.reset()
                                        if (level!=null && n==AudioRecord.ERROR_DEAD_OBJECT && !retriedMic) {
                                            retriedMic=true
                                            triedId=0
                                        }
                                    } else have+=n
                                }
                            }
                        }
                        if (have==pcm.size) {
                            meter?.measure(pcm, false)
                            level?.process(pcm)
                            meter?.measure(pcm, true)
                            packet('A',pcm)
                            have=0
                        }
                    } else {
                        if (triedId!=0) {
                            micMeter.reset()
                            level?.reset()
                        }
                        releaseMic(); have=0; triedId=0; retriedMic=false
                    }
                    Thread.sleep(3)
                }
            }
            if (local == null) android.util.Log.i("LindaUSB",
                "transport ended eof=${ended.get()} cancelled=$cancelled leaseAge=${now()-lease}")
            reader.join(25000)
        } catch (e: Exception) {
            android.util.Log.w("LindaUSB", "session ended: "+e.javaClass.simpleName)
        }
        finally {
            micMeter.reset()
            releaseMic()
            demand=UsbDemand.OFF
            // EOF tells the detached owner to restore USB before we release the session.
            process?.let {
                runCatching { it.outputStream.close() }
                runCatching {
                    if (!it.waitFor(25, java.util.concurrent.TimeUnit.SECONDS)) it.destroy()
                    else {
                        val code = it.exitValue()
                        android.util.Log.i("LindaUSB", "guardian exit=$code")
                        if (!cancelled && local != null) localError = local.failure(code, receivedReady.get())
                    }
                }
            }
            guest=false
            running=false
            ui.post { if (!running) Webcam.syncPcMic(false, false) }
        }
    }
}
