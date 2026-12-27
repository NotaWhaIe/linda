package com.skycatslab.bridge

import com.skycatslab.angelika.WifiTls

import android.content.Context
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.net.*
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** Personal Redmi build only. Only a pinned workstation may connect. No exported components. */
internal object Transport {
    private const val PHONE = "192.168.0.26"
    private const val PC = "192.168.0.13"
    @Volatile private var active: SSLSocket? = null
    fun close() { runCatching { active?.close() } }

    private fun home() = NetworkInterface.getByName("wlan0")?.let { nic ->
        nic.isUp && nic.inetAddresses.toList().any { it.hostAddress == PHONE }
    } == true

    fun listen(app: Context, running: () -> Boolean) {
        check(android.os.Build.VERSION.SDK_INT == 29)
        val pin = app.assets.open("client.der").use { it.readBytes() }
        fun valid() = running() && home()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(WifiTls.ALIAS)) {
            KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(WifiTls.ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // Conscrypt hashes the handshake before it passes it to AndroidKeyStore.
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE).build())
                generateKeyPair()
            }
        }
        val pub = File(app.noBackupFilesDir, "wifi-server.der")
        val der = store.getCertificate(WifiTls.ALIAS).encoded
        if (!pub.exists() || !pub.readBytes().contentEquals(der)) pub.writeBytes(der)
        val tls = WifiTls.context(store, pin)
        val script = app.assets.open("wifi_guard.sh").bufferedReader().use { it.readText() }
        if (!valid()) return
        tls.serverSocketFactory.createServerSocket(37564, 2, InetAddress.getByName(PHONE)).use { server ->
            server.soTimeout = 2000
            while (valid()) {
                val peer = try { server.accept() as SSLSocket } catch (_: SocketTimeoutException) { continue }
                peer.use {
                    if (peer.inetAddress.hostAddress == PC) {
                        try {
                            val input = WifiTls.authenticate(peer, pin)
                            check(valid())
                            active = peer
                            val heartbeat = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
                            guarded(script, { valid() && SystemClock.elapsedRealtime() - heartbeat.get() < 20000 }) { adb ->
                                peer.outputStream.write(1)
                                thread(isDaemon = true, name = "RedmiBridgeReply") {
                                    try { adb.getInputStream().copyTo(peer.outputStream, 32768) }
                                    catch (_: Exception) {} finally { runCatching { peer.close() } }
                                }
                                try {
                                    WifiTls.receive(input, adb.getOutputStream()) {
                                        heartbeat.set(SystemClock.elapsedRealtime())
                                        !adb.isClosed
                                    }
                                } finally { active = null }
                            }
                        } catch (e: Exception) {
                            Log.i("RedmiBridge", "closed: " + e.javaClass.simpleName +
                                if (e is IllegalStateException) " " + e.message else "")
                        }
                    }
                }
            }
        }
    }

    private fun guarded(script: String, valid: () -> Boolean, relay: (Socket) -> Unit) {
        val proc = ProcessBuilder("su", "-c", "set -- ${android.os.Process.myUid()}\n$script")
            .redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
        val lease = proc.outputStream.bufferedWriter()
        val result = proc.inputStream.bufferedReader()
        try {
            val until = SystemClock.elapsedRealtime() + 10000
            while (proc.isAlive && !result.ready() && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
            check(result.ready() && result.readLine() == "READY") { "ADB guard unavailable" }
            val adb = (1..30).firstNotNullOfOrNull {
                if (!proc.isAlive) return@firstNotNullOfOrNull null
                try { Socket("127.0.0.1", 37565) }
                catch (_: ConnectException) { Thread.sleep(200); null }
            } ?: error("adbd did not start")
            adb.use {
                check(valid() && proc.isAlive)
                val guard = thread(isDaemon = true, name = "RedmiBridgeLease") {
                    try {
                        while (!adb.isClosed && valid()) {
                            lease.write("keep\n")
                            lease.flush()
                            if (result.readLine() != "OK") break
                            Thread.sleep(10000)
                        }
                    } catch (_: Exception) {} finally { adb.close() }
                }
                try { relay(adb) } finally { guard.interrupt() }
            }
        } finally {
            runCatching { lease.close() }
            proc.waitFor(5, TimeUnit.SECONDS)
            result.close()
        }
    }
}
