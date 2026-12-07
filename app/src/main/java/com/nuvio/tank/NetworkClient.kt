package com.nuvio.tank

import android.content.Context
import coil.Coil
import coil.ImageLoader
import coil.memory.MemoryCache
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.Security
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

object NetworkClient {
    lateinit var httpClient: OkHttpClient
        private set

    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        initialized = true

        // 1. Register Conscrypt (BoringSSL) for modern TLS 1.2/1.3 cipher support on Android 5.1
        val conscrypt = Conscrypt.newProvider()
        Security.insertProviderAt(conscrypt, 1)

        // 2. Load Mozilla's modern root CAs from res/raw/mozilla_cacerts.pem
        val trustManager = buildMozillaTrustManager(context)
        val sslContext = SSLContext.getInstance("TLS", conscrypt).apply {
            init(null, arrayOf(trustManager), null)
        }

        httpClient = OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        // 3. Configure Coil to use our Conscrypt OkHttpClient + strict RAM limits for 1 GB stick
        val imageLoader = ImageLoader.Builder(context)
            .okHttpClient(httpClient)
            .allowRgb565(true)
            .memoryCache {
                MemoryCache.Builder(context)
                    .maxSizePercent(0.12)
                    .build()
            }
            .build()
        Coil.setImageLoader(imageLoader)
    }

    private fun buildMozillaTrustManager(context: Context): X509TrustManager {
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        val cf = CertificateFactory.getInstance("X.509")
        val pemText = context.resources.openRawResource(R.raw.mozilla_cacerts)
            .bufferedReader().use { it.readText() }

        // Extract clean PEM blocks so Android 5.1's CertificateFactory doesn't choke on comments
        val certRegex = Regex(
            "-----BEGIN CERTIFICATE-----[\\s\\S]*?-----END CERTIFICATE-----"
        )
        var idx = 0
        for (match in certRegex.findAll(pemText)) {
            runCatching {
                val cert = cf.generateCertificate(
                    ByteArrayInputStream(match.value.toByteArray(Charsets.US_ASCII))
                )
                keyStore.setCertificateEntry("ca_${idx++}", cert)
            }
        }

        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore)
        }
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}