package com.skycatslab.angelika

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * MIUI clips window brightness to a nonzero minimum on the desk Redmi. Only on the
 * tested build, let an independent shell turn that last step off. No saved system
 * settings are changed. EOF, lack of fresh main-thread pulses or normal cancellation
 * release the override. A new backlight level from Android always takes precedence.
 */
internal class ClockBacklight : AutoCloseable {
    private val ui = Handler(Looper.getMainLooper())
    private val pulses = ArrayBlockingQueue<Long>(1)
    @Volatile private var closed = false
    private val pulse = object : Runnable {
        override fun run() {
            if (!closed) {
                pulses.offer(SystemClock.elapsedRealtime())
                ui.postDelayed(this, 900L)
            }
        }
    }
    private val begin = Runnable {
        pulse.run()
        thread(name = "ClockLight") {
            synchronized(lock) {
                if (!closed) runCatching { hold() }.onFailure {
                    Log.w("LindaClock", "Minimum brightness only: ${it.javaClass.simpleName}")
                }
            }
            ui.post { close() }
        }
    }

    fun start() {
        if (Build.DEVICE == "angelican" && Build.VERSION.INCREMENTAL == "V12.0.14.0.QCSRUXM" &&
            KernelWebcam.selected) ui.postDelayed(begin, 1_500L)
    }

    private fun hold() {
        val process = ProcessBuilder("su", "-c", SCRIPT).start()
        process.outputStream.use { pipe ->
            process.inputStream.bufferedReader().use { reader ->
                if (reader.readLine() != "ready") return
                while (!closed && process.isAlive) {
                    val sent = pulses.poll(2, TimeUnit.SECONDS) ?: break
                    if (closed || SystemClock.elapsedRealtime() - sent !in 0..1_200L) break
                    pipe.write("dim\n".toByteArray())
                    pipe.flush()
                }
            }
        }
        // Never destroy the shell while its EXIT handler is restoring the display.
        process.waitFor(6, TimeUnit.SECONDS)
    }

    override fun close() {
        closed = true
        ui.removeCallbacks(begin)
        ui.removeCallbacks(pulse)
        pulses.offer(-1L)
    }

    companion object {
        private val lock = Any()
        private val SCRIPT = """
            p=/sys/class/leds/lcd-backlight/brightness
            on() { timeout 2 dumpsys display | grep -q '^  mScreenState=ON${'$'}'; }
            owned=no
            restore() {
                if [ "${'$'}owned" = yes ] && on && read -r b < "${'$'}p" && [ "${'$'}b" = 0 ]; then
                    echo "${'$'}before" > "${'$'}p"
                fi
            }
            trap restore EXIT
            trap 'exit 1' HUP TERM INT
            on || exit 1
            echo ready
            read -t 3 pulse && [ "${'$'}pulse" = dim ] || exit 1
            read -r before < "${'$'}p" && [ "${'$'}before" -ge 1 ] && [ "${'$'}before" -le 15 ] || exit 1
            echo 0 > "${'$'}p" || exit 1
            owned=yes
            while read -t 3 pulse && [ "${'$'}pulse" = dim ]; do :; done
            exit 0
        """.trimIndent()
    }
}
