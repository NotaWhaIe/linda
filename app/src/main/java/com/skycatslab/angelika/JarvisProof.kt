package com.skycatslab.angelika

import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/** The cache is untrusted transport. Only the pinned laptop can sign a fresh challenge. */
internal class JarvisProof(private val dir: File, modulus: String, private val now: () -> Long) {
    private val key = modulus.takeIf { it.isNotEmpty() }?.let {
        KeyFactory.getInstance("RSA").generatePublic(
            RSAPublicKeySpec(BigInteger(it,16), BigInteger.valueOf(65537)))
    }
    private val request = File(dir, "jarvis.challenge")
    private val random = SecureRandom()
    private fun nonce() = ByteArray(24).also { random.nextBytes(it) }.let {
        Base64.getUrlEncoder().withoutPadding().encodeToString(it)
    }
    private val session = nonce()
    private var paired = false

    // Guest mode is only valid when the phone started without ADB.
    fun grant(profile: String?, valid: () -> Boolean): Char? = when (profile) {
        "READY adb" -> if (ask(true, 10000, valid)) 'D' else null
        "READY none" -> if (key == null && valid()) 'G' else null
        else -> null
    }

    fun ask(before: Boolean, timeout: Long, valid: () -> Boolean): Boolean {
        if (key == null || before == paired || !valid()) return false
        val phase = if (before) "stock" else "usb"
        val token = nonce()
        val message = "LindaUSB1.$phase.$session.$token"
        val reply = File(dir, "jarvis.$token")
        val temp = File.createTempFile("challenge", ".part", dir)
        val deadline = now() + timeout
        try {
            temp.writeText(message)
            if (!temp.renameTo(request)) return false
            while (valid() && now() < deadline) {
                if (reply.isFile) {
                    val ok = runCatching {
                        val bytes = ByteArray(345)
                        val count = reply.inputStream().use { it.read(bytes) }
                        count == 344 && Signature.getInstance("SHA256withRSA").run {
                            initVerify(key)
                            update(message.toByteArray())
                            verify(Base64.getDecoder().decode(bytes.copyOf(count)))
                        }
                    }.getOrDefault(false)
                    if (ok && valid() && now() < deadline) {
                        paired = true
                        return true
                    }
                    return false
                }
                Thread.sleep(80)
            }
            return false
        } finally {
            temp.delete()
            request.delete()
            reply.delete()
        }
    }
}
