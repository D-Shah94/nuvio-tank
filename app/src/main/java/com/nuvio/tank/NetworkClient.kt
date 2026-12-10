package com.nuvio.tank

import android.content.Context
import android.graphics.Bitmap
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.dnsoverhttps.DnsOverHttps
import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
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
    @Volatile
    private var streamingClientInstance: OkHttpClient? = null
    @Volatile
    private var youtubeStreamingClientInstance: OkHttpClient? = null
    private val initLock = Any()

    /**
     * Prefers IPv4 addresses ahead of IPv6 when using System DNS to avoid dual-stack
     * connection stalls on routers/ISPs with flaky IPv6 on Fire OS 5.
     */
    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            if (all.size <= 1) return all
            val v4 = all.filterIsInstance<Inet4Address>()
            if (v4.isEmpty() || v4.size == all.size) return all
            return v4 + all.filter { it !is Inet4Address }
        }
    }

    val httpClient: OkHttpClient
        get() = clientInstance ?: synchronized(initLock) {
            clientInstance ?: buildClient(appContext).also { clientInstance = it }
        }

    /**
     * Dedicated HTTP/1.1 streaming client for Movies/TV/Anime (Debrid) & Live TV (IPTV).
     * Uses its own Dispatcher & ConnectionPool so Coil posters, addon catalogs, and EPG
     * downloads can never starve playback sockets.
     */
    val streamingHttpClient: OkHttpClient
        get() = streamingClientInstance ?: synchronized(initLock) {
            streamingClientInstance ?: buildStreamingClient(forceHttp11 = true).also {
                streamingClientInstance = it
            }
        }

    /**
     * Dedicated HTTP/2 + HTTP/1.1 streaming client for YouTube (googlevideo.com).
     */
    val youtubeStreamingHttpClient: OkHttpClient
        get() = youtubeStreamingClientInstance ?: synchronized(initLock) {
            youtubeStreamingClientInstance ?: buildStreamingClient(forceHttp11 = false).also {
                youtubeStreamingClientInstance = it
            }
        }

    fun configure(context: Context) {
        appContext = context.applicationContext

        val imageLoader = ImageLoader.Builder(appContext)
            .callFactory { httpClient }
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

    fun rebuildForDnsChange() {
        synchronized(initLock) {
            clientInstance = null
            streamingClientInstance = null
            youtubeStreamingClientInstance = null
        }
        warmupAsync()
    }

    private fun buildStreamingClient(forceHttp11: Boolean): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 8
        }
        val builder = httpClient.newBuilder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
        if (forceHttp11) {
            builder.protocols(listOf(Protocol.HTTP_1_1))
        }
        return builder.build()
    }

    private fun buildClient(context: Context): OkHttpClient {
        val baseBuilder = OkHttpClient.Builder()
            .dns(ipv4FirstDns)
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
            baseBuilder.sslSocketFactory(sslContext.socketFactory, trustManager)
        }

        val bootstrapClient = baseBuilder.build()
        val dohProvider = runCatching { TankStorage.getSettings(context).dohProvider }.getOrDefault("system")
        val dohDns = buildDnsOverHttps(bootstrapClient, dohProvider)

        return if (dohDns != null) {
            bootstrapClient.newBuilder().dns(dohDns).build()
        } else {
            bootstrapClient
        }
    }

    private fun buildDnsOverHttps(bootstrapClient: OkHttpClient, provider: String): DnsOverHttps? {
        val config = when (provider.lowercase()) {
            "cloudflare" -> "https://cloudflare-dns.com/dns-query" to listOf("1.1.1.1", "1.0.0.1")
            "google" -> "https://dns.google/dns-query" to listOf("8.8.8.8", "8.8.4.4")
            "quad9" -> "https://dns.quad9.net/dns-query" to listOf("9.9.9.9", "149.112.112.112")
            "adguard" -> "https://dns.adguard-dns.com/dns-query" to listOf("94.140.14.14", "94.140.15.15")
            else -> return null
        }
        return runCatching {
            val ips = config.second.map { InetAddress.getByName(it) }
            DnsOverHttps.Builder()
                .client(bootstrapClient)
                .url(config.first.toHttpUrl())
                .bootstrapDnsHosts(ips)
                .includeIPv6(false)
                .build()
        }.getOrNull()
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
