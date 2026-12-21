package com.skycatslab.angelika

import android.content.Context
import java.io.File

/** Private cache shared with the paired PC via ADB run-as. No network listener. */
internal object DeskLink {
    enum class Request { STATUS, CALC, NOTEPAD, CAMERA_ON, CAMERA_OFF }

    fun command(words: List<String>): Request? = when (words.joinToString(" ")) {
        "включи веб камеру", "включи вебкамеру", "включи вэб камеру" -> Request.CAMERA_ON
        "выключи веб камеру", "выключи вебкамеру", "выключи вэб камеру" -> Request.CAMERA_OFF
        "статус компьютера", "нагрузка компьютера", "загрузка компьютера",
        "какая нагрузка на компьютер" -> Request.STATUS
        "открой калькулятор на компьютере", "запусти калькулятор на компьютере" -> Request.CALC
        "открой блокнот на компьютере", "запусти блокнот на компьютере" -> Request.NOTEPAD
        else -> null
    }

    enum class LegionMode(val title: String) {
        QUIET("Тихий"), BALANCED("Сбалансированный"), PERFORMANCE("Производительность")
    }

    data class Stats(val cpu: Int, val gpu: Int?, val ram: Int, val nonce: String,
                     val cpuTemp: Int? = null, val gpuTemp: Int? = null,
                     val mode: LegionMode? = null) {
        fun speech() = "Процессор загружен на $cpu процентов. " +
            (gpu?.let { "Видеокарта на $it процентов. " } ?: "") +
            "Занято $ram процентов памяти."
    }

    fun parse(line: String, now: Long): Stats? {
        val p = line.trim().split(' ')
        if ((p.size != 5 && p.size !in 7..8) || !p.last().matches(Regex("[a-f0-9]{16}"))) return null
        val timestamp = p[0].toLongOrNull() ?: return null
        if (timestamp !in (now - 25)..(now + 2)) return null
        fun level(i: Int) = p[i].toIntOrNull()?.takeIf { it in 0..100 }
        fun temperature(index: Int): Int? = if (p.size >= 7)
            p[index].toIntOrNull()?.takeIf { it in 1..125 } else null
        val mode = if (p.size == 8) when (p[6]) {
            "1" -> LegionMode.QUIET
            "2" -> LegionMode.BALANCED
            "3" -> LegionMode.PERFORMANCE
            else -> null
        } else null
        return Stats(level(1) ?: return null, if (p[2] == "-") null else level(2) ?: return null,
            level(3) ?: return null, p.last(), temperature(4), temperature(5), mode)
    }

    fun read(context: Context): Stats? = runCatching {
        val file = File(context.cacheDir, "desk.status")
        if (file.length() !in 1L..128L) return null
        parse(file.readText(), System.currentTimeMillis() / 1000)
    }.getOrNull()

    fun handle(context: Context, request: Request): String {
        if (request == Request.CAMERA_ON || request == Request.CAMERA_OFF)
            return Webcam.set(context, request == Request.CAMERA_ON)
        val stats = read(context) ?: return "Нет связи с компьютером по USB"
        if (request == Request.STATUS) return stats.speech()
        val target = File(context.cacheDir, "desk.request")
        val tmp = File(context.cacheDir, "desk.tmp")
        return try {
            tmp.writeText(stats.nonce + " " + request.name)
            if (tmp.renameTo(target)) "Передаю команду на компьютер" else "Ошибка связи с компьютером"
        } catch (_: java.io.IOException) { "Не удалось записать команду" }
    }
}
