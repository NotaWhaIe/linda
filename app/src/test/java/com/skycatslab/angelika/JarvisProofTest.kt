package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class JarvisProofTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = folder.root
    private val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pin = (pair.public as RSAPublicKey).modulus.toString(16)
    private var tick = 0L
    private var last = ""
    @Test fun ramUsesTheSameSignatureAndDoesNotLeaveFiles() {
        val box = ProofMailbox()
        val proof = JarvisProof(dir,pin) { tick++ }
        fun reply(correct: Boolean): Boolean {
            val msg = box.current() ?: return true
            if (box.response(msg) != null) return true
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(pair.private)
                update((if (correct) msg else "other").toByteArray())
                Base64.getEncoder().encodeToString(sign())
            }
            box.accept("unrelated $signature")
            assertNull(box.response(msg))
            box.accept(msg.substringAfterLast('.') + " " + signature)
            assertFalse(File(dir,"jarvis.challenge").exists())
            return true
        }
        assertTrue(proof.ask(true, 100, box) { reply(true) })
        assertNull(box.current())
        assertFalse(proof.ask(false, 100, box) { reply(false) })
        assertNull(box.current())
        assertTrue(proof.ask(false, 100, box) { reply(true) })
        assertNull(box.current())
    }
    private fun answer(message: String? = null, delay: Long = 0): Boolean {
        val request = File(dir, "jarvis.challenge")
        if (request.exists()) {
            val value = request.readText()
            val sig = Signature.getInstance("SHA256withRSA").run {
                initSign(pair.private)
                update((message ?: value).toByteArray())
                sign()
            }
            last = value
            File(dir, "jarvis."+value.substringAfterLast('.')).writeText(Base64.getEncoder().encodeToString(sig))
            tick += delay
        }
        return true
    }
    @Test fun neverDowngradeAnAdbSessionToGuest() {
        val noKey = JarvisProof(dir,"") { tick++ }
        assertNull(noKey.grant("READY adb") { true })
        assertNull(noKey.grant("READY guest") { true })
        assertNull(noKey.grant(null) { true })
        assertNull(noKey.grant("READY none") { false })
        assertEquals('G', noKey.grant("READY none") { true })
        val proof = JarvisProof(dir,pin) { tick++ }
        assertNull(proof.grant("READY none") { true })
        assertNull(proof.grant("READY adb") { answer(delay=10001) })
        assertEquals('D', proof.grant("READY adb") { answer() })
    }
    @Test fun requiresFreshSignaturesAndBothPhases() {
        val proof = JarvisProof(dir,pin) { tick++ }
        assertFalse(proof.ask(false,50) { answer() })
        assertTrue(proof.ask(true,50) { answer() })
        val stock = last
        assertFalse(proof.ask(true,50) { answer() })
        assertFalse(proof.ask(false,50) { answer(stock) })
        assertTrue(proof.ask(false,50) { answer() })
        val replay = last
        assertFalse(proof.ask(false,50) { answer(replay) })
        assertFalse(proof.ask(false,50) { answer(delay=50) })
        assertFalse(proof.ask(false,50) { false })
        assertFalse(JarvisProof(dir,pin) { tick++ }.ask(true,50) { answer(stock) })
        assertTrue(dir.list()!!.isEmpty())
    }
    @Test fun missingKeyAndOldFilesAreNotProof() {
        assertFalse(JarvisProof(dir,"") { tick++ }.ask(true,2) { true })
        File(dir,"jarvis.old").writeText("cached")
        assertFalse(JarvisProof(dir,pin) { tick++ }.ask(true,2) { true })
        assertFalse(JarvisProof(dir,"f".repeat(512)) { tick++ }.ask(true,50) { answer() })
    }
}
