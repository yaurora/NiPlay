package com.shilapi.niplay.ntda3

import android.content.Context
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Enables TLSv1.2 on Android 4.4 (API 19) sockets and trusts Cloudflare/Let's Encrypt modern
 * public root CAs alongside the platform trust store without relaxing certificate checks.
 */
internal object Ntda3OtaTls {
    private val lock = Any()
    @Volatile private var cachedSocketFactory: SSLSocketFactory? = null

    fun configure(connection: HttpURLConnection, context: Context) {
        if (connection is HttpsURLConnection) {
            connection.sslSocketFactory = socketFactory(context.applicationContext)
        }
    }

    internal fun socketFactory(context: Context): SSLSocketFactory {
        cachedSocketFactory?.let { return it }
        synchronized(lock) {
            cachedSocketFactory?.let { return it }
            val systemTrustManager = defaultTrustManager(null)
            val bundledTrustManager = loadBundledTrustManager(context)
            val combinedTrustManager = CompositeX509TrustManager(systemTrustManager, bundledTrustManager)
            val sslContext = SSLContext.getInstance("TLSv1.2")
            sslContext.init(null, arrayOf(combinedTrustManager), null)
            return Tls12SocketFactory(sslContext.socketFactory).also {
                cachedSocketFactory = it
            }
        }
    }

    private fun loadBundledTrustManager(context: Context): X509TrustManager {
        val certificateFactory = CertificateFactory.getInstance("X.509")
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
        }
        context.resources.openRawResource(R.raw.niplay_ota_ca_roots).use { input ->
            val certificates = certificateFactory.generateCertificates(input)
            var index = 0
            for (certificate in certificates) {
                keyStore.setCertificateEntry("ota-root-$index", certificate)
                index++
            }
            if (index == 0) {
                throw CertificateException("No X.509 root certificates found in niplay_ota_ca_roots")
            }
        }
        return defaultTrustManager(keyStore)
    }

    private fun defaultTrustManager(keyStore: KeyStore?): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(keyStore)
        return factory.trustManagers
            .filterIsInstance<X509TrustManager>()
            .firstOrNull()
            ?: throw IllegalStateException("No X509TrustManager available")
    }

    private class CompositeX509TrustManager(
        private val primary: X509TrustManager,
        private val secondary: X509TrustManager,
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
            try {
                primary.checkClientTrusted(chain, authType)
            } catch (_: CertificateException) {
                secondary.checkClientTrusted(chain, authType)
            }
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            try {
                primary.checkServerTrusted(chain, authType)
            } catch (primaryFailure: CertificateException) {
                try {
                    secondary.checkServerTrusted(chain, authType)
                } catch (_: CertificateException) {
                    throw primaryFailure
                }
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> {
            val combined = ArrayList<X509Certificate>(
                primary.acceptedIssuers.size + secondary.acceptedIssuers.size,
            )
            combined.addAll(primary.acceptedIssuers)
            combined.addAll(secondary.acceptedIssuers)
            return combined.toTypedArray()
        }
    }

    private class Tls12SocketFactory(
        private val delegate: SSLSocketFactory,
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(): Socket = patch(delegate.createSocket())

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int,
        ): Socket = patch(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val supported = socket.supportedProtocols?.toSet() ?: emptySet()
                if ("TLSv1.2" in supported) {
                    socket.enabledProtocols = supported
                        .filter { it == "TLSv1.2" || it == "TLSv1.3" }
                        .toTypedArray()
                }
            }
            return socket
        }
    }
}
