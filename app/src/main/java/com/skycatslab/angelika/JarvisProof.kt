package com.skycatslab.angelika

import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/** A transport slot, never a grant. Verification below is identical for both transports. */
internal class ProofMailbox {
    private var message: String? = null
    private var reply: ByteArray? = null
    @Synchronized fun current() = message
    @Synchronized fun begin(value: String) {
        message = value
        reply = null
    }
    @Synchronized fun accept(packet: String) {
        val token = message?.substringAfterLast('.') ?: return
        if (reply == null && packet.startsWith("$token ") && packet.length == token.length + 345)
            reply = packet.substring(token.length + 1).toByteArray(Charsets.US_ASCII)
    }
    @Synchronized fun response(value: String) = if (value == message) reply else null
    @Synchronized fun end(value: String) {
        if (message == value) { message = null; reply = null }
    }
}

/** Both the cache and the pipes are untrusted transports. */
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
        "READY adb" -> if (ask(true, 10000, valid = valid)) 'D' else null
        "READY none" -> if (key == null && valid()) 'G' else null
        else -> null
    }

    fun ask(before: Boolean, timeout: Long, mailbox: ProofMailbox? = null, valid: () -> Boolean): Boolean {
        if (key == null || before == paired || !valid()) return false
        val phase = if (before) "stock" else "usb"
        val token = nonce()
        val message = "LindaUSB1.$phase.$session.$token"
        val reply = File(dir, "jarvis.$token")
        val temp = if (mailbox == null) File.createTempFile("challenge", ".part", dir) else null
        val deadline = now() + timeout
        try {
            if (temp != null) {
                temp.writeText(message)
                if (!temp.renameTo(request)) return false
            } else mailbox!!.begin(message)
            while (valid() && now() < deadline) {
                val answer = mailbox?.response(message)
                if (answer != null || mailbox == null && reply.isFile) {
                    val ok = runCatching {
                        val bytes = answer ?: ByteArray(345)
                        val count = answer?.size ?: reply.inputStream().use { it.read(bytes) }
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
            if (mailbox != null) mailbox.end(message) else {
                temp?.delete()
                request.delete()
                reply.delete()
            }
        }
    }
}
