package com.skycatslab.angelika

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import org.json.JSONObject
import org.vosk.Recognizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal object ChatGptVoiceEndPhrase {
    private val separators = Regex("[^\\p{L}\\p{N}]+")
    private val commands = setOf("джарвис стоп", "джарвис заверши разговор")
    private val quotationCue = Regex(
        "(^| )(дословно|в кавычках|(повтори|прочитай|произнеси|цитирую) (эту )?фразу)( |$)"
    )

    fun matches(text: String): Boolean = normalize(text) in commands

    fun introducesQuotation(text: String): Boolean = quotationCue.containsMatchIn(normalize(text))

    private fun normalize(text: String): String =
        text.lowercase(Locale.ROOT).replace(separators, " ").trim()
}

/** Uses a separate, non-communication stream while the verified project Voice UI is visible. */
@RequiresApi(29)
internal class ChatGptVoiceEndCapture(
    private val context: Context,
    private val recognizer: Recognizer,
    private val onCommand: (startMs: Long, endMs: Long) -> Unit
) {
    private val running = AtomicBoolean()
    @Volatile var released = false
        private set
    private val mainHandler = Handler(Looper.getMainLooper())

    fun start() {
        running.set(true)
        Thread(::listen, "ChatGptVoiceEnd").start()
    }

    fun stop() {
        running.set(false)
    }

    @SuppressLint("MissingPermission")
    private fun listen() {
        val rate = 16_000
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        var ownsRecorder = false
        try {
            recognizer.use { decoder ->
                if (!running.get()) return
                decoder.setWords(true)
                val minBuffer = AudioRecord.getMinBufferSize(rate, channel, encoding)
                check(minBuffer > 0)
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channel, encoding,
                    maxOf(minBuffer * 2, 8192)
                )
                try {
                    ownsRecorder = true
                    check(recorder.state == AudioRecord.STATE_INITIALIZED)
                    if (!running.get()) return
                    recorder.startRecording()
                    check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    MonitorLog.add(context, "VOICE_END_CAPTURE_STARTED session=${recorder.audioSessionId}")
                    val samples = ShortArray(800)
                    var sampleCount = 0L
                    var silencedAtMs = SystemClock.elapsedRealtime()
                    var lastSilenced: Boolean? = null
                    var quotationUntilMs = 0L
                    while (running.get()) {
                        val count = recorder.read(samples, 0, samples.size)
                        if (!running.get()) break
                        check(count > 0)
                        val now = SystemClock.elapsedRealtime()
                        sampleCount += count
                        val silenced = recorder.activeRecordingConfiguration?.isClientSilenced != false
                        if (silenced) silencedAtMs = now
                        if (lastSilenced != silenced) {
                            lastSilenced = silenced
                            MonitorLog.add(context, "VOICE_END_CAPTURE_SILENCED value=$silenced")
                        }
                        if (!decoder.acceptWaveForm(samples, count)) continue
                        val result = JSONObject(decoder.result)
                        val text = result.optString("text")
                        if (ChatGptVoiceEndPhrase.introducesQuotation(text)) {
                            quotationUntilMs = now + 3_000L
                        }
                        if (!ChatGptVoiceEndPhrase.matches(text)) continue
                        val words = result.optJSONArray("result") ?: continue
                        if (words.length() !in 2..3) continue
                        val audioOrigin = now - sampleCount * 1000L / rate
                        val startMs = audioOrigin + (words.getJSONObject(0).getDouble("start") * 1000).toLong()
                        val lastWord = words.getJSONObject(words.length() - 1)
                        val endMs = audioOrigin + (lastWord.getDouble("end") * 1000).toLong()
                        if (startMs <= silencedAtMs || endMs !in startMs..now) continue
                        if (startMs < quotationUntilMs) {
                            MonitorLog.add(context, "VOICE_END_COMMAND_REJECTED reason=quotation")
                            continue
                        }
                        MonitorLog.add(context, "VOICE_END_COMMAND_HEARD ageMs=${now - endMs}")
                        mainHandler.postDelayed({
                            if (running.get()) onCommand(startMs, endMs)
                        }, (endMs + 250L - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                    }
                } finally {
                    runCatching { recorder.stop() }
                    recorder.release()
                    ownsRecorder = false
                }
            }
        } catch (error: Exception) {
            MonitorLog.add(context, "VOICE_END_CAPTURE_FAILED type=${error.javaClass.simpleName}")
        } finally {
            running.set(false)
            released = !ownsRecorder
            MonitorLog.add(context, if (released) "VOICE_END_CAPTURE_STOPPED" else "VOICE_END_CAPTURE_RELEASE_FAILED")
        }
    }
}
