package com.skycatslab.angelika

import java.io.DataInputStream
import java.io.OutputStream
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.*

/** Only this app's server identity and one exact client certificate. No system CAs. */
internal object WifiTls {
    const val ALIAS = "LindaWifi2"
    fun context(store: KeyStore, client: ByteArray, password: CharArray? = null): SSLContext {
        val cert = store.getCertificate(ALIAS) as X509Certificate
        val privateKey = store.getKey(ALIAS, password) as PrivateKey
        val key = object : X509ExtendedKeyManager() {
            override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = null
            override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
            override fun getServerAliases(type: String?, issuers: Array<out Principal>?) =
                if (type == "EC") arrayOf(ALIAS) else null
            override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
                getServerAliases(type, issuers)?.firstOrNull()
            override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) =
                getServerAliases(type, issuers)?.firstOrNull()
            override fun getCertificateChain(alias: String?) = if (alias == ALIAS) arrayOf(cert) else null
            override fun getPrivateKey(alias: String?) = if (alias == ALIAS) privateKey else null
        }
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkServerTrusted(chain: Array<out X509Certificate>, auth: String) {
                throw CertificateException()
            }
            override fun checkClientTrusted(chain: Array<out X509Certificate>, auth: String) {
                if (chain.size != 1 || !MessageDigest.isEqual(chain[0].encoded, client))
                    throw CertificateException()
                chain[0].checkValidity()
            }
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(key), arrayOf(trust), null) }
    }

    fun authenticate(socket: SSLSocket, client: ByteArray, protocol: Int = 0x4c414431): DataInputStream {
        socket.soTimeout = 6000
        socket.enabledProtocols = arrayOf("TLSv1.2")
        socket.enabledCipherSuites = arrayOf("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256")
        socket.needClientAuth = true
        socket.startHandshake()
        check(MessageDigest.isEqual(socket.session.peerCertificates.first().encoded, client))
        val input = DataInputStream(socket.inputStream)
        check(input.readInt() == protocol)
        socket.soTimeout = 16000
        return input
    }

    // Only the PC-to-phone stream is framed. Empty frames renew an idle session.
    fun receive(input: DataInputStream, adb: OutputStream, valid: () -> Boolean) {
        val buffer = ByteArray(32768)
        while (valid()) {
            val size = input.readUnsignedShort()
            require(size <= buffer.size)
            if (size > 0) {
                input.readFully(buffer, 0, size)
                adb.write(buffer, 0, size)
            }
        }
    }
}
