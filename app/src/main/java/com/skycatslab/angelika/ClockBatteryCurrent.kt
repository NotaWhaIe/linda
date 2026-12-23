package com.skycatslab.angelika

import android.os.Build
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException

/** On this Redmi Android reports zero in both directions. Only the clock owns this reader. */
internal class ClockBatteryCurrent(
    private val start: () -> Process? = {
        if (Build.DEVICE == "angelican" && Build.VERSION.INCREMENTAL == "V12.0.14.0.QCSRUXM" &&
            KernelWebcam.selected) ProcessBuilder("su", "-c", SCRIPT).start() else null
    }
) : Closeable {
    private var process: Process? = null
    private var failed = false

    // Called serially on Dispatchers.IO. Never prompt for access on every refresh.
    suspend fun read(plugged: Int): Int? {
        if (plugged <= 0) {
            close()
            return null
        }
        if (failed) return null
        // A previously successful reader can exit on its idle timeout during suspend.
        if (process?.isAlive == false) close()
        val result = try {
            val p = process ?: start()?.also { process = it }
            if (p == null) null else sample(p)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        if (result == null) {
            failed = true
            close()
        }
        return result
    }

    private suspend fun sample(p: Process): Int? {
        p.outputStream.write("now\n".toByteArray())
        p.outputStream.flush()
        val input = p.inputStream
        return withTimeoutOrNull(1_200L) {
            val line = StringBuilder()
            while (line.length <= 10) {
                if (input.available() == 0) {
                    if (!p.isAlive) return@withTimeoutOrNull null
                    delay(20)
                    continue
                }
                val c = input.read()
                if (c == -1) return@withTimeoutOrNull null
                if (c == 10) return@withTimeoutOrNull line.toString().toIntOrNull()
                    ?.takeIf { it in -10_000_000..10_000_000 }
                line.append(c.toChar())
            }
            null
        }
    }

    override fun close() {
        val p = process ?: return
        process = null
        runCatching { p.outputStream.close() }
        p.destroy()
    }

    private companion object {
        const val SCRIPT = """
            while read -t 15 request && [ "${'$'}request" = now ]; do
                read -r value < /sys/class/power_supply/battery/current_now || exit 1
                echo "${'$'}value"
            done
        """
    }
}
