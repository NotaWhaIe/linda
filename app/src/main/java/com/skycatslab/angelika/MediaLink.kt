package com.skycatslab.angelika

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
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** Personal Redmi build only. USB provisioning is mandatory. No exported components. */
internal object MediaLink {
    private const val PHONE = "192.168.0.26"
    private const val PC = "192.168.0.13"
    @Volatile private var started = false

    @Synchronized fun start(context: Context) {
        if (started || !BuildConfig.DEBUG || !KernelWebcam.paired || android.os.Build.VERSION.SDK_INT != 29) return
        started = true
        val app = context.applicationContext
        thread(name = "LindaWifi", isDaemon = true) {
            val client = File(app.noBackupFilesDir, "wifi-client.der")
            if (!client.isFile) {
                started = false
                return@thread
            }
            DeskPipe.start(app.cacheDir)
            while (client.isFile) {
                try {
                    val pin = client.readBytes()
                    require(pin.size in 128..4096)
                    listen(app, pin) { client.isFile && client.readBytes().contentEquals(pin) && home() }
                } catch (e: Exception) {
                    Log.w("LindaWifi", "offline: " + e.javaClass.simpleName)
                }
                Thread.sleep(10000)
            }
            started = false
        }
    }

    private fun home() = NetworkInterface.getByName("wlan0")?.let { nic ->
        nic.isUp && nic.inetAddresses.toList().any { it.hostAddress == PHONE }
    } == true

    private fun listen(app: Context, pin: ByteArray, valid: () -> Boolean) {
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
        WifiMedia.listen(tls, pin, PHONE, PC, valid)
    }
}
