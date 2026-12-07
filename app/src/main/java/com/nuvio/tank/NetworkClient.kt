package com.nuvio.tank

import android.content.Context
import android.graphics.Bitmap
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.Security
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

object NetworkClient {
    private lateinit var appContext: Context

    @Volatile
    private var clientInstance: OkHttpClient? = null
    private val initLock = Any()

    val httpClient: OkHttpClient
        get() = clientInstance ?: synchronized(initLock) {
            clientInstance ?: buildClient(appContext).also { clientInstance = it }
        }

    fun configure(context: Context) {
        appContext = context.applicationContext

        val imageLoader = ImageLoader.Builder(appContext)
            .callFactory { httpClient.newCall(it) }
            .bitmapConfig(Bitmap.Config.RGB_565)
            .allowRgb565(true)
            .memoryCache {
                MemoryCache.Builder(appContext)
                    .maxSizePercent(0.12)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(appContext.cacheDir, "poster_cache"))
                    .maxSizeBytes(24L * 1024L * 1024L)
                    .build()
            }
            .build()
        Coil.setImageLoader(imageLoader)
    }

    fun warmupAsync() {
        Thread({ runCatching { httpClient } }, "nuvio-tls-warmup").apply {
            isDaemon = true
            start()
        }
    }

    private fun buildClient(context: Context): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        runCatching {
            val conscrypt = Conscrypt.newProvider()
            if (Security.getProvider(conscrypt.name) == null) {
                Security.insertProviderAt(conscrypt, 1)
            }
            val trustManager = buildCompositeTrustManager(context)
            val sslContext = SSLContext.getInstance("TLS", conscrypt).apply {
                init(null, arrayOf(trustManager), null)
            }
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
        }

        return builder.build()
    }

    private fun buildCompositeTrustManager(context: Context): X509TrustManager {
        val mozillaTm = buildMozillaTrustManager(context)
        val systemTm = runCatching {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(null as KeyStore?)
            }
            tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        }.getOrNull()

        if (systemTm == null) return mozillaTm

        val combinedIssuers = (mozillaTm.acceptedIssuers.toList() + systemTm.acceptedIssuers.toList())
            .distinct()
            .toTypedArray()

        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
                try {
                    mozillaTm.checkClientTrusted(chain, authType)
                } catch (_: CertificateException) {
                    systemTm.checkClientTrusted(chain, authType)
                }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                try {
                    mozillaTm.checkServerTrusted(chain, authType)
                } catch (_: CertificateException) {
                    systemTm.checkServerTrusted(chain, authType)
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = combinedIssuers
        }
    }

    private fun buildMozillaTrustManager(context: Context): X509TrustManager {
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        val cf = CertificateFactory.getInstance("X.509")
        val pemText = context.resources.openRawResource(R.raw.mozilla_cacerts)
            .bufferedReader().use { it.readText() }

        val certRegex = Regex("-----BEGIN CERTIFICATE-----[\\s\\S]*?-----END CERTIFICATE-----")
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
