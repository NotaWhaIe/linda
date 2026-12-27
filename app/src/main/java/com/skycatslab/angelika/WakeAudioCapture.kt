package com.skycatslab.angelika

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.os.Process
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10

/**
 * Owns the ONE microphone for the full lifetime of the assistant.
 *
 * - While idle, audio is processed locally by Vosk and a short PCM pre-roll
 *   is kept in RAM (never written to storage).
 * - On wake word, decoding pauses, but the SAME AudioRecord keeps capturing
 *   the whole question while Realtime connects.
 * - After the Realtime session is ready, cached PCM is replayed in order and
 *   all new samples go through the same queue to the Realtime connection.
 * - Returning to idle resets Vosk without reopening the microphone.
 *
 * Audio source is 16 kHz PCM16 mono. RealtimeSpeechClient resamples to 24 kHz.
 */
class WakeAudioCapture(
    private val context: Context,
    private val model: Model,
    private val onRecognizedPhrase: (String) -> Unit,
    private val canRetryName: () -> Boolean,
    private val onPartial: (String) -> Unit,
    private val onCaptureError: (String) -> Unit,
    private val onDiagnostic: (String) -> Unit,
    private val onInputLevel: (Float) -> Unit = {}
) {
    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHUNK_BYTES = 3_200                 // 100 ms
        private const val PRE_ROLL_CHUNKS = 60               // 6 seconds
        private const val MAX_HANDOFF_CHUNKS = 360           // 36 seconds including pre-roll
        private const val SEND_QUEUE_CAPACITY = 450         // 45 seconds
        private const val FIRST_TURN_END_TIMEOUT_MS = 9_000L
    }

    private enum class Mode { WAKE, BUFFER, STREAM }
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<ByteArray>(SEND_QUEUE_CAPACITY)
    private val shortHistory = ArrayDeque<ByteArray>()
    private val wakeBacklog = ArrayDeque<ByteArray>()
    private val main = Handler(Looper.getMainLooper())
    private var mode = Mode.WAKE
    private var streamConsumer: ((ByteArray) -> Unit)? = null
    private var recordingThread: Thread? = null
    private var streamingThread: Thread? = null
    private var recognizer: Recognizer? = null // owned by recordingThread
    @Volatile private var needsNewRecognizer = true
    @Volatile private var streamGeneration = 0L
    private var lastPartial = ""
    private var wakeTurnAwaitingEnd = false
    private var wakeTurnStartedAtMs = 0L
    private var wakeTurnDurationMs = 0L
    private var wakeTurnHasEndMarker = false
    private val endOfInitialTurnMarker = ByteArray(0)
    private var bufferedOverrun = false
    private var lostRealtimeFrames = 0
    @Volatile private var recorder: AudioRecord? = null
    // AEC must be attached to the actual shared AudioRecord session before
    // recording starts; creating a second effect later is not a substitute.
    private var echoCanceler: AcousticEchoCanceler? = null
    val aecEnabled: Boolean get() = echoCanceler?.enabled == true

    // Only the local Vosk session owns this audio mode. It is restored BEFORE
    // the microphone is handed to the separate ChatGPT application.
    private var localAudioManager: AudioManager? = null
    private var localPreviousMode = AudioManager.MODE_NORMAL
    private var localPreviousSpeakerphone = false
    private var localAudioModeOwned = false

    private fun enterLocalDuplexMode() {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val beforeMode = manager.mode
        val beforeSpeaker = manager.isSpeakerphoneOn
        if (beforeMode != AudioManager.MODE_NORMAL) {
            // Never override a phone call or another app already controlling
            // communication audio. The local recognizer can still start.
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_SKIPPED mode=$beforeMode " +
                "speakerphone=$beforeSpeaker reason=external_audio_mode")
            return
        }
        try {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (manager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                MonitorLog.add(context, "LOCAL_DUPLEX_MODE_FAILED observedMode=${manager.mode}")
                return
            }
            // Record ownership as soon as mode changes. If routing fails,
            // stop() must still restore the original audio mode.
            localAudioManager = manager
            localPreviousMode = beforeMode
            localPreviousSpeakerphone = beforeSpeaker
            localAudioModeOwned = true
            val wired = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                device.isSink && (device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    device.type == AudioDeviceInfo.TYPE_LINE_ANALOG)
            }
            // Preserve 3.5 mm AUX routing when present, otherwise use the
            // built-in loudspeaker (not the phone earpiece).
            manager.isSpeakerphoneOn = !wired
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_ENTER " +
                "previousMode=$beforeMode currentMode=${manager.mode} " +
                "previousSpeakerphone=$beforeSpeaker speakerphone=${manager.isSpeakerphoneOn} " +
                "wired=$wired")
        } catch (error: Exception) {
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_ERROR " +
                "type=${error.javaClass.simpleName} observedMode=${manager.mode}")
            // Audio processing may still work without the requested mode.
            // A successful partial switch is restored on close.
        }
    }

    private fun leaveLocalDuplexMode() {
        if (!localAudioModeOwned) return
        val manager = localAudioManager ?: return
        localAudioModeOwned = false
        localAudioManager = null
        val observedMode = runCatching { manager.mode }.getOrDefault(-1)
        if (observedMode == AudioManager.MODE_IN_COMMUNICATION) {
            runCatching { manager.isSpeakerphoneOn = localPreviousSpeakerphone }
            runCatching { manager.mode = localPreviousMode }
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_EXIT " +
                "restoredMode=${manager.mode} " +
                "speakerphone=${manager.isSpeakerphoneOn}")
        } else {
            // A different audio owner changed the mode while we were active.
            // Do not overwrite its choice during ChatGPT handoff.
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_EXIT_SKIPPED " +
                "observedMode=$observedMode reason=mode_changed_externally")
        }
    }

    val audioSessionId: Int get() = recorder?.audioSessionId ?: 0
    val active: Boolean get() = running.get()
    internal val ownsLocalDuplex: Boolean
        get() {
            val rec = recorder ?: return false
            return active && localAudioModeOwned && rec.recordingState == AudioRecord.RECORDSTATE_RECORDING &&
                (android.os.Build.VERSION.SDK_INT < 29 ||
                    runCatching { rec.activeRecordingConfiguration?.isClientSilenced == false }.getOrDefault(false))
        }
    private val startupMute = UsbMicRoute()
    @Volatile private var dictation: UsbMicRoute? = null

    private class NameAudio(val window: UsbStandby.Window, val generation: Long, val serial: Long, val data: ByteArray) {
        val endMs = android.os.SystemClock.elapsedRealtime()
    }
    private val nameAudio = LinkedBlockingQueue<NameAudio>(6)
    private var nameThread: Thread? = null
    private val playback = PlaybackReference(context)
    private val verifying = AtomicBoolean()
    @Volatile private var discontinuity = 0L

    private val verifierLock = Any()

    private fun verifyName(pcm: ByteArray, endMs: Long, name: String, region: WakeRegion,
                           current: () -> Boolean, accepted: () -> Unit) {
        if (!verifying.compareAndSet(false, true)) return
        val testing = wakeDryRun(context)
        val gap = discontinuity
        val reference = playback.snapshot(endMs)
        fun valid() = running.get() && gap == discontinuity && current() &&
            android.os.SystemClock.elapsedRealtime() - endMs in 0..4000L
        Thread({
            try {
                if (!valid()) return@Thread
                val similarity = playback.match(reference, pcm, endMs, region)
                val score = similarity?.let { (it * 100).toInt() } ?: -1
                if (similarity != null && similarity >= PlaybackMatch.ECHO_THRESHOLD) {
                    val ms = android.os.SystemClock.elapsedRealtime() - endMs
                    MonitorLog.add(context, "WAKE_REJECT_PLAYBACK match=$score delayMs=$ms")
                    return@Thread
                }
                if (!valid()) return@Thread
                val clip = region.padded(pcm)
                // Capture the model reference before stop() can release its native handle.
                val full = synchronized(verifierLock) {
                    if (!running.get()) return@Thread
                    Recognizer(model, SAMPLE_RATE.toFloat())
                }
                val result = full.use {
                    it.setWords(true)
                    it.acceptWaveForm(clip, clip.size)
                    JSONObject(it.finalResult)
                }
                if (!valid()) return@Thread
                val words = result.optJSONArray("result")
                if (words == null || words.length() == 0 ||
                    !AssistantVoiceCommandParser.isBareName(result.optString("text"), name)) {
                    MonitorLog.add(context, "WAKE_REJECT_FULL match=$score")
                    return@Thread
                }
                val ms = android.os.SystemClock.elapsedRealtime() - endMs
                if (!valid()) return@Thread
                val event = when {
                    testing || wakeDryRun(context) -> "WAKE_TEST_PASS"
                    else -> "WAKE_VERIFIED"
                }
                MonitorLog.add(context, "$event match=$score delayMs=$ms")
                if (event == "WAKE_VERIFIED") main.post { if (valid() && !wakeDryRun(context)) accepted() }
            } catch (_: Exception) {
                if (running.get()) MonitorLog.add(context, "WAKE_VERIFY_FAILED")
            } finally {
                verifying.set(false)
            }
        }, "LindaVerifyName").apply { start() }
    }

    // The USB reader never waits for Vosk. Only a final, standalone name can leave this thread.
    internal fun listenForUsbName(onName: (UsbStandby.Window) -> Unit) {
        if (nameThread != null) return
        playback.start()
        nameThread = Thread({
            try {
                val name = AssistantClockSettingsStore.load(context).name
                // Include unknown speech so that unrelated words need not match the name.
                val decoder = if (name.equals("Джарвис", true) || name.equals("Jarvis", true))
                    Recognizer(model, SAMPLE_RATE.toFloat(),
                        """["джарвис", "сервис", "сервиса", "сервисы", "сервер", "завис", "жар", "жарко", "держись", "отзовись", "запись", "остановись", "час", "завтра", "включи", "выключи", "привет", "[unk]"]""")
                else Recognizer(model, SAMPLE_RATE.toFloat())
                decoder.use {
                    decoder.setWords(true)
                    var previous: UsbStandby.Window? = null
                    var generation = -1L
                    var expected = 0L
                    var fedChunks = 0L
                    val recent = ArrayDeque<ByteArray>()
                    fun current(window: UsbStandby.Window, ticket: Long) =
                        running.get() && streamGeneration == ticket && dictation?.ticket == null &&
                            KernelWebcam.idleWindow(capturing = true) === window
                    while (running.get()) {
                        val part = nameAudio.poll(120, TimeUnit.MILLISECONDS)
                        if (part == null || !current(part.window, part.generation)) {
                            if (previous != null && !current(previous, generation)) {
                                decoder.reset()
                                recent.clear()
                                previous = null
                            }
                            continue
                        }
                        val window = part.window
                        val ticket = part.generation
                        if (previous !== window || generation != ticket || expected != part.serial) {
                            recent.clear()
                            decoder.reset()
                            previous = window
                            generation = ticket
                            MonitorLog.add(context, "USB_NAME_ARMED")
                        }
                        expected = part.serial + 1
                        recent.addLast(part.data)
                        while (recent.size > 30) recent.removeFirst()
                        fedChunks++
                        if (!decoder.acceptWaveForm(part.data, part.data.size)) continue
                        val utterance = recent.toList()
                        recent.clear()
                        val result = JSONObject(decoder.result)
                        val phrase = result.optString("text")
                        if (phrase.isBlank() || !current(window, ticket)) continue
                        if ("[unk]" in phrase || !AssistantVoiceCommandParser.isBareName(phrase, name)) continue
                        val words = result.optJSONArray("result") ?: continue
                        if (words.length() == 0) continue
                        val seconds = words.getJSONObject(words.length() - 1).getDouble("end") -
                            words.getJSONObject(0).getDouble("start")
                        val confidence = (0 until words.length()).minOf { i ->
                            words.getJSONObject(i).optDouble("conf", 0.0)
                        }
                        if (!usbNameMatches(phrase, name, seconds, confidence)) {
                            if (name.equals("Джарвис", true)) MonitorLog.add(context, "USB_NAME_REJECTED weak_or_short")
                            continue
                        }
                        val region = WakeRegion.locate(fedChunks, utterance.size * 5,
                            words.getJSONObject(0).getDouble("start"),
                            words.getJSONObject(words.length()-1).getDouble("end"))
                        if (region == null) {
                            MonitorLog.add(context, "WAKE_REJECT_TIMING")
                            continue
                        }
                        val pcm = ByteArray(utterance.size * CHUNK_BYTES)
                        utterance.forEachIndexed { index, chunk -> chunk.copyInto(pcm, index * CHUNK_BYTES) }
                        verifyName(pcm, part.endMs, name, region, { current(window, ticket) }) { onName(window) }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) MonitorLog.add(context, "USB_NAME_FAILED type=${e.javaClass.simpleName}")
            }
        }, "LindaUsbName").apply { start() }
    }

    internal fun dictate(sink: UsbMicRoute?): Boolean = synchronized(lock) {
        if (sink != null && (!active || mode != Mode.WAKE || dictation != null && dictation !== startupMute)) return false
        dictation = sink
        streamGeneration++
        shortHistory.clear()
        needsNewRecognizer = true
        true
    }
    private var lastDisplayLevel = 0f

    private fun openInput(source: Int, minBuffer: Int): AudioRecord {
        val rec = AudioRecord(
            source,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            wakeBufferBytes(minBuffer, source == MediaRecorder.AudioSource.VOICE_RECOGNITION)
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            error("Не удалось открыть микрофон")
        }
        recorder = rec
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)
            echoCanceler?.enabled = true
        }
        MonitorLog.add(context, "LOCAL_DUPLEX_AEC_SETUP " +
            "session=${rec.audioSessionId} available=${AcousticEchoCanceler.isAvailable()} " +
            "enabled=$aecEnabled hasControl=${echoCanceler?.hasControl() == true} " +
            "mode=${(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode}")
        onDiagnostic("AEC общего микрофона до начала записи: " +
            (if (aecEnabled) "включён" else "недоступен"))
        rec.startRecording()
        MonitorLog.add(context, "LOCAL_DUPLEX_RECORD_STARTED " +
            "session=${rec.audioSessionId} source=$source frames=${rec.bufferSizeInFrames} " +
                "inputRouteType=${rec.routedDevice?.type ?: -1} " +
            "aecEnabled=$aecEnabled hasControl=${echoCanceler?.hasControl() == true}")
        check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            "Запись с микрофона не запустилась"
        }
        return rec
    }

    private fun releaseInput() {
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { recorder?.release() }
        recorder = null
    }

    fun start(pcStandby: Boolean = false) {
        if (!running.compareAndSet(false, true)) return
        // Discard from the very first read, even before the service binds a route.
        if (pcStandby) dictation = startupMute
        try {
            // Must precede AudioRecord creation and AEC session attachment.
            // Unlike a transient change made only when TTS starts, this keeps
            // the platform echo reference active during the whole local mode.
            enterLocalDuplexMode()
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            require(minBuffer > 0) { "Запись PCM16/16 кГц не поддерживается" }
            // The call preset on this Redmi can suppress distant speech before Vosk sees it.
            // Keep one capture session, including when the PC borrows the microphone.
            val cable = context.registerReceiver(null, android.content.IntentFilter(
                "android.hardware.usb.action.USB_STATE"))?.getBooleanExtra("connected", false) == true
            val preferSpeech = KernelWebcam.paired && !pcStandby && !cable &&
                AssistantVoiceCommandParser.isBareName("джарвис", AssistantClockSettingsStore.load(context).name)
            val rec = openWakeInput(preferSpeech, ::releaseInput) { speech ->
                val source = if (speech) MediaRecorder.AudioSource.VOICE_RECOGNITION
                    else MediaRecorder.AudioSource.VOICE_COMMUNICATION
                openInput(source, minBuffer)
            }
            recordingThread = Thread({ readLoop(rec) }, "CassandraSingleMic").apply { start() }
        } catch (e: Exception) {
            running.set(false)
            releaseInput()
            leaveLocalDuplexMode()
            throw e
        }
    }

    /** Called immediately after Vosk detects the word. Audio never stops. */
    fun beginHandoff(wakeFinal: Boolean = false) {
        synchronized(lock) {
            if (mode != Mode.WAKE || dictation != null) return
            mode = Mode.BUFFER
            // Copy pre-roll from before the wake-word detection. It includes
            // «Cassandra» itself and the start of the question.
            wakeBacklog.clear()
            shortHistory.forEach { wakeBacklog.addLast(it) }
            wakeTurnAwaitingEnd = true
            wakeTurnStartedAtMs = android.os.SystemClock.elapsedRealtime()
            wakeTurnDurationMs = 0L
            wakeTurnHasEndMarker = false
            if (wakeFinal) markWakeUtteranceEndLocked()
            bufferedOverrun = false
        }
    }

    // This marker is queued AFTER the last audio frame of the first utterance.
    // Realtime will commit that initial audio item explicitly instead of
    // depending on server VAD to discover the wake-to-dialogue handoff.
    private fun markWakeUtteranceEndLocked() {
        if (!wakeTurnAwaitingEnd || wakeTurnHasEndMarker) return
        wakeTurnAwaitingEnd = false
        wakeTurnHasEndMarker = true
        when (mode) {
            Mode.BUFFER -> wakeBacklog.addLast(endOfInitialTurnMarker)
            Mode.STREAM -> if (!sendQueue.offer(endOfInitialTurnMarker)) {
                main.post { onCaptureError("Нет места для маркера окончания первого вопроса") }
            }
            Mode.WAKE -> Unit
        }
    }

    /**
     * Realtime is configured. Send all pre-recorded chunks before any live
     * chunks. No second AudioRecord is opened and no audio gap is introduced.
     */
    fun attachRealtime(
        consumer: (ByteArray) -> Unit,
        onBufferedAudioSent: (Int) -> Unit = {},
        onInitialUtteranceEnd: (Long) -> Unit = {}
    ) {
        var cachedChunks = 0
        var cachedBytes = 0L
        synchronized(lock) {
            check(running.get()) { "Mic capture is no longer active" }
            if (mode == Mode.WAKE) {
                // The user entered dialogue via the button, with no wake word.
                wakeBacklog.clear()
            }
            sendQueue.clear()
            cachedChunks = wakeBacklog.count { it.isNotEmpty() }
            cachedBytes = wakeBacklog.sumOf { it.size.toLong() }
            wakeBacklog.forEach { chunk ->
                if (!sendQueue.offer(chunk)) lostRealtimeFrames++
            }
            wakeBacklog.clear()
            streamConsumer = consumer
            mode = Mode.STREAM
            streamGeneration++
        }
        val generation = streamGeneration
        streamingThread = Thread({
            streamLoop(generation, cachedChunks, onBufferedAudioSent, onInitialUtteranceEnd)
        },
            "CassandraMicUploader").apply { start() }
        main.post {
            val audioDurationMs = cachedBytes * 1000 / (SAMPLE_RATE * 2)
            onDiagnostic("Непрерывный микрофон: накоплено ${cachedChunks} PCM-фрагментов, " +
                "${audioDurationMs} мс звука (включая пробуждение и вопрос)")
            if (bufferedOverrun) onDiagnostic("ВНИМАНИЕ: слишком долгое подключение, начало буфера сокращено")
        }
    }

    /** Stop forwarding to OpenAI; start local wake-word recognition again. */
    fun resumeWake() {
        synchronized(lock) {
            streamConsumer = null
            mode = Mode.WAKE
            streamGeneration++
            sendQueue.clear()
            wakeBacklog.clear()
            shortHistory.clear()
            lostRealtimeFrames = 0
            wakeTurnAwaitingEnd = false
            wakeTurnHasEndMarker = false
            wakeTurnDurationMs = 0L
            bufferedOverrun = false
            needsNewRecognizer = true
            lastPartial = ""
        }
    }

    fun stop() {
        synchronized(verifierLock) { if (!running.compareAndSet(true, false)) return }
        synchronized(lock) { streamConsumer = null; streamGeneration++; sendQueue.clear() }
        runCatching { recorder?.stop() }
        recordingThread?.join(1000L)
        nameAudio.clear()
        nameThread?.join(1000L)
        nameThread = null
        playback.close()
        streamingThread?.join(500L)
        recordingThread = null
        streamingThread = null
        releaseInput()
        leaveLocalDuplexMode() // Before ChatGPT Voice is launched.
        main.post { onInputLevel(0f) }
    }

    // Command dispatch uses Vosk's completed utterances, never transient partials.
    // This prevents a partial name-only hypothesis from launching ChatGPT before
    // a following "выключи микрофон" has been recognized.

    @Volatile private var hypothesisId = 0L

    private fun retryName(result: JSONObject, fed: Long, epoch: Long, id: Long, original: String) {
        val clip = runCatching {
            val words = result.getJSONArray("result")
            val history = synchronized(lock) {
                shortHistory.toList().takeLast(minOf(fed, PRE_ROLL_CHUNKS.toLong()).toInt())
            }
            FirstNameCheck.clip(history, fed, words.getJSONObject(0).getDouble("start"),
                words.getJSONObject(words.length() - 1).getDouble("end"))
        }.getOrNull()
        val started = android.os.SystemClock.elapsedRealtime()
        val test = wakeDryRun(context)
        fun current() = synchronized(lock) {
            running.get() && mode == Mode.WAKE && dictation == null && streamGeneration == epoch &&
                hypothesisId == id && android.os.SystemClock.elapsedRealtime() - started < 2500
        }
        main.post {
            if (!current()) return@post
            if (clip == null || !canRetryName() || !verifying.compareAndSet(false, true)) {
                onRecognizedPhrase(original)
                return@post
            }
            Thread({
                val pass = try {
                    val decoder = synchronized(verifierLock) {
                        if (!running.get()) return@Thread
                        Recognizer(model, SAMPLE_RATE.toFloat(), FirstNameCheck.grammar(original))
                    }
                    decoder.use {
                        it.setWords(true)
                        it.acceptWaveForm(clip, clip.size)
                        val result = JSONObject(it.finalResult)
                        val words = result.optJSONArray("result")
                        if (words?.length() != 1) false else {
                            val word = words.getJSONObject(0)
                            FirstNameCheck.confirmed(result.optString("text"), word.optDouble("conf"),
                                word.optDouble("end") - word.optDouble("start"))
                        }
                    }
                } catch (_: Exception) {
                    false
                } finally {
                    verifying.set(false)
                }
                main.post completed@{
                    if (!current() || test != wakeDryRun(context)) return@completed
                    val useName = pass && canRetryName() && KernelWebcam.liveMicKey() == null
                    if (test) android.util.Log.d("LindaWake", "retryName=$useName")
                    onRecognizedPhrase(if (useName) "джарвис" else original)
                }
            }, "LindaCheckFirst").start()
        }
    }

    private fun readLoop(rec: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val readBuffer = ByteArray(CHUNK_BYTES)
        var reads = 0L
        var fed = 0L
        var lastWordEnd = Double.NEGATIVE_INFINITY
        val retryEnabled = rec.audioSource == MediaRecorder.AudioSource.VOICE_RECOGNITION
        var testPeak = 0.0
        var testFrames = 0
        var testDecodeMs = 0L
        var lastGeneration = streamGeneration
        var lastSink = dictation
        var lastRequest: UsbMicRoute.Ticket? = null
        var idle: UsbStandby.Window? = null
        val nameBuffer = ByteArray(CHUNK_BYTES)
        var nameBytes = 0
        var nameSerial = 0L
        var filled = 0
        try {
            while (running.get()) {
                val sink = dictation
                val ticket = streamGeneration
                val request = sink?.ticket
                val window = if (request == null && sink != null && sink !== startupMute)
                    KernelWebcam.idleWindow(capturing = true) else null
                if (request !== lastRequest || sink !== lastSink || window !== idle ||
                    (sink != null && ticket != lastGeneration)) {
                    // Discard the partial Vosk frame and the AudioRecord backlog in
                    // both directions. Never replay previous speech into a new owner.
                    filled = 0
                    idle = window
                    nameBytes = 0
                    nameSerial++
                    nameAudio.clear()
                    lastSink = sink
                    lastRequest = request
                    lastGeneration = ticket
                    lastPartial = ""
                    while (running.get() && rec.read(readBuffer,0,readBuffer.size,AudioRecord.READ_NON_BLOCKING)>0) {}
                    continue
                }
                val read = rec.read(readBuffer, filled, if (sink != null) 320-filled else minOf(320,readBuffer.size-filled))
                if (read <= 0) {
                    if (read < 0 && running.get()) error("AudioRecord.read вернул $read")
                    continue
                }
                if (request !== sink?.ticket || sink !== dictation || (ticket != streamGeneration && (sink != null || mode == Mode.WAKE))) {
                    filled = 0
                    continue
                }
                filled += read and -2
                if (sink != null) {
                    if (filled == 320) {
                        if (request != null) {
                            val usable = android.os.Build.VERSION.SDK_INT < 29 || runCatching {
                                rec.activeRecordingConfiguration?.isClientSilenced == false
                            }.getOrDefault(false)
                            if (usable) UsbDictation.offer(request, readBuffer)
                            else UsbDictation.silenced(request)
                        } else if (window != null && KernelWebcam.idleWindow(capturing = true) === window) {
                            readBuffer.copyInto(nameBuffer, nameBytes, 0, filled)
                            nameBytes += filled
                            if (nameBytes == nameBuffer.size) {
                                nameBytes = 0
                                if (!nameAudio.offer(NameAudio(window, ticket, nameSerial++, nameBuffer.copyOf()))) {
                                    discontinuity++
                                    nameAudio.clear()
                                }
                            }
                        }
                        filled = 0
                    }
                    continue
                }
                if (filled < readBuffer.size) continue
                val data = readBuffer.copyOf()
                filled = 0
                val rms = FirstNameCheck.rms(data)
                if (data.size >= 2) {
                    if (BuildConfig.DEBUG) {
                        testPeak = maxOf(testPeak, rms)
                        if (++testFrames == 10) {
                            testFrames = 0
                            if (wakeDryRun(context)) android.util.Log.d("LindaWake",
                                "peakDb=" + (20 * log10(testPeak.coerceAtLeast(1e-6))).toInt() +
                                    " decodeMs=$testDecodeMs")
                            testPeak = 0.0
                            testDecodeMs = 0
                        }
                    }
                    // Display-only gain, independent of the decoder.
                    val displayRms = rms * 80.0
                    val db = 20.0 * log10(displayRms.coerceAtLeast(1.0e-6))
                    val linear = ((db + 48.0) / 42.0).coerceIn(0.0, 1.0).toFloat()
                    lastDisplayLevel = if (linear > lastDisplayLevel) linear else lastDisplayLevel * 0.72f + linear * 0.28f
                    val display = lastDisplayLevel
                    main.post { onInputLevel(display) }
                }
                var currentMode: Mode? = null
                synchronized(lock) {
                    if (dictation != null || ticket != streamGeneration && mode == Mode.WAKE) return@synchronized
                    currentMode = mode
                    when (mode) {
                        Mode.WAKE -> {
                            shortHistory.addLast(data)
                            while (shortHistory.size > PRE_ROLL_CHUNKS) shortHistory.removeFirst()
                        }
                        Mode.BUFFER -> {
                            wakeBacklog.addLast(data)
                            while (wakeBacklog.size > MAX_HANDOFF_CHUNKS) {
                                wakeBacklog.removeFirst()
                                bufferedOverrun = true
                            }
                        }
                        Mode.STREAM -> if (!sendQueue.offer(data)) {
                            lostRealtimeFrames++
                            if (lostRealtimeFrames == 1) {
                                main.post { onCaptureError(
                                    "Слишком медленная отправка аудио: переполнена очередь микрофона"
                                ) }
                            }
                        }
                    }
                }
                if (currentMode == null) continue
                if (currentMode != Mode.WAKE) {
                    val shouldDecode = synchronized(lock) { wakeTurnAwaitingEnd }
                    if (shouldDecode) {
                        val completed = recognizer?.acceptWaveForm(data, data.size) == true
                        val waitedMs = android.os.SystemClock.elapsedRealtime() - wakeTurnStartedAtMs
                        synchronized(lock) {
                            if (wakeTurnAwaitingEnd) {
                                wakeTurnDurationMs += data.size * 1000L / (SAMPLE_RATE * 2)
                                if (completed || waitedMs >= FIRST_TURN_END_TIMEOUT_MS) {
                                    markWakeUtteranceEndLocked()
                                    if (!completed) main.post { onDiagnostic(
                                        "Vosk: за 9 секунд нет окончания первой реплики; " +
                                        "фиксирую накопленный вопрос по защитному тайм-ауту") }
                                }
                            }
                        }
                    }
                }
                if (currentMode == Mode.WAKE) {
                    val decodeStart = if (BuildConfig.DEBUG) android.os.SystemClock.elapsedRealtime() else 0L
                    if (needsNewRecognizer) {
                        recognizer?.close()
                        recognizer = Recognizer(model, SAMPLE_RATE.toFloat()).apply {
                            if (retryEnabled) setWords(true)
                        }
                        fed = 0L
                        lastWordEnd = Double.NEGATIVE_INFINITY
                        needsNewRecognizer = false
                    }
                    val vosk = recognizer ?: continue
                    val input = if (retryEnabled)
                        FirstNameCheck.decoderInput(data, rms)
                    else data
                    val finalized = vosk.acceptWaveForm(input, input.size)
                    reads++
                    fed++
                    val json = if (finalized) vosk.result else vosk.partialResult
                    if (BuildConfig.DEBUG) testDecodeMs = maxOf(testDecodeMs,
                        android.os.SystemClock.elapsedRealtime() - decodeStart)
                    val result = runCatching { JSONObject(json) }.getOrNull() ?: continue
                    val rawHypothesis = result.optString(if (finalized) "text" else "partial", "").trim()
                    if (rawHypothesis.isNotBlank()) hypothesisId++
                    if (rawHypothesis != lastPartial && (finalized || reads % 2L == 0L)) {
                        lastPartial = rawHypothesis
                        val epoch = ticket
                        main.post {
                            val valid = synchronized(lock) {
                                mode == Mode.WAKE && streamGeneration == epoch
                            }
                            if (valid) onPartial(rawHypothesis)
                        }
                    }
                    if (finalized && rawHypothesis.isNotBlank()) {
                        if (retryEnabled) {
                            val words = result.optJSONArray("result")
                            val pause = (words?.optJSONObject(0)?.optDouble("start") ?: Double.NaN) - lastWordEnd
                            lastWordEnd = words?.optJSONObject(words.length() - 1)?.optDouble("end") ?: fed / 10.0
                            if (FirstNameCheck.candidate(rawHypothesis, pause)) {
                                retryName(result, fed, ticket, hypothesisId, rawHypothesis)
                                continue
                            }
                        }
                        val epoch = ticket
                        main.post {
                            val valid = synchronized(lock) {
                                mode == Mode.WAKE && streamGeneration == epoch
                            }
                            if (valid) onRecognizedPhrase(rawHypothesis)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) main.post { if (running.get()) onCaptureError(e.message ?: "Ошибка микрофона") }
        } finally {
            runCatching { recognizer?.close() }
            recognizer = null
        }
    }

    private fun streamLoop(
        generation: Long,
        cachedFrames: Int,
        onBufferedAudioSent: (Int) -> Unit,
        onInitialUtteranceEnd: (Long) -> Unit
    ) {
        var cachedLeft = cachedFrames
        if (cachedLeft == 0) main.post { onBufferedAudioSent(0) }
        while (running.get() && streamGeneration == generation) {
            val chunk = try { sendQueue.poll(150L, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            if (chunk == null) {
                synchronized(lock) { if (mode != Mode.STREAM || streamGeneration != generation) return }
                continue
            }
            val callback = synchronized(lock) {
                if (mode == Mode.STREAM && streamGeneration == generation) streamConsumer else null
            } ?: return
            if (chunk === endOfInitialTurnMarker) {
                onInitialUtteranceEnd(wakeTurnDurationMs)
                continue
            }
            callback(chunk)
            if (cachedLeft > 0) {
                cachedLeft--
                if (cachedLeft == 0) {
                    main.post {
                        if (running.get() && streamGeneration == generation) {
                            onBufferedAudioSent(cachedFrames)
                        }
                    }
                }
            }
        }
    }
}

// Vosk can occupy the reader for over a second on the first word. AudioRecord
// keeps capturing during that time. Capacity does not change the 10 ms reads.
internal fun wakeBufferBytes(minBytes: Int, speech: Boolean): Int {
    val twoSecondsPcm16 = WakeAudioCapture.SAMPLE_RATE * 2 * 2
    return maxOf(minBytes * 2, if (speech) twoSecondsPcm16 else 8192)
}

/** Only fall back on input setup failure. Close the first session before opening another. */
internal inline fun <T> openWakeInput(speech: Boolean, release: () -> Unit, open: (Boolean) -> T): T {
    if (speech) try {
        return open(true)
    } catch (failure: Exception) {
        if (failure !is IllegalStateException && failure !is IllegalArgumentException &&
            failure !is UnsupportedOperationException) throw failure
        release()
    }
    return open(false)
}
