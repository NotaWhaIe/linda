package com.skycatslab.angelika

/** One explicit phone choice. Never inferred from a failed companion proof. */
internal enum class LocalUsb(val command: String, private val profile: String, private val confirm: Char) {
    VIDEO("exec /sbin/linda-guardian local-video", "video", 'V'),
    CALL("exec /sbin/linda-guardian local-call", "call", 'C');

    companion object {
        // Android 10 MIUI. The app receives only a yes/no result, never window contents.
        const val CHOOSER = "^ *mCurrentFocus=Window[{][0-9a-f]+ u0 com[.]android[.]settings/(com[.]android[.]settings[.])?Settings[$]UsbDetailsActivity[}]$"
        fun chooserFocused(): Boolean = runCatching {
            val p = ProcessBuilder("su", "-c",
                "/system/bin/dumpsys window displays | /system/bin/grep -E '$CHOOSER' >/dev/null")
                .redirectError(ProcessBuilder.Redirect.to(java.io.File("/dev/null"))).start()
            try {
                p.waitFor(550, java.util.concurrent.TimeUnit.MILLISECONDS) && p.exitValue() == 0
            } finally { p.destroy() }
        }.getOrDefault(false)
    }

    fun failure(code: Int, ready: Boolean): String? = when {
        code == 0 -> null
        code == 13 && !ready -> "Проверьте доступ Линды в Magisk → Superuser"
        code == 12 -> "Проверьте режим USB"
        code == 19 || code == 24 -> "Проверьте возврат ADB"
        else -> "USB · ошибка $code"
    }

    fun grant(line: String?): Char? = when (line) {
        "READY $profile-adb", "READY $profile-none" -> confirm
        else -> null
    }
}
