package com.nuvio.tank

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader

data class LiveChannel(
    val name: String,
    val group: String,
    val url: String,
    val logo: String? = null,
    val addonBaseUrl: String? = null,
    val addonType: String? = null,
    val addonChannelId: String? = null
)

data class LiveTvLoadResult(
    val channels: List<LiveChannel>,
    val errorMessage: String? = null
)

object LiveTvEngine {
    private const val MAX_CHANNELS = 3000
    private const val MAX_LINE_CHARS = 8192

    private var cachedKey: String = ""
    private var cachedChannels: List<LiveChannel> = emptyList()

    fun clearCache() {
        cachedKey = ""
        cachedChannels = emptyList()
    }

    private fun compact(value: String): String = String(value.toCharArray())

    suspend fun loadChannels(
        context: Context,
        forceRefresh: Boolean = false
    ): LiveTvLoadResult = withContext(Dispatchers.IO) {
        val m3uUrl = TankStorage.getM3uUrl(context).trim()
        val tvAddons = TankStorage.getAddons(context)
            .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA }
            .flatMap { addon ->
                addon.catalogs
                    .filter { it.type == "tv" || it.type == "channel" }
                    .map { addon to it }
            }

        val cacheKey = "$m3uUrl|${tvAddons.joinToString(",") { "${it.first.manifestUrl}:${it.second.id}" }}"
        if (!forceRefresh && cacheKey == cachedKey && cachedChannels.isNotEmpty()) {
            return@withContext LiveTvLoadResult(cachedChannels, null)
        }

        val parsed = mutableListOf<LiveChannel>()
        var m3uError: String? = null

        // 1. Parse user's M3U playlist (if configured)
        if (m3uUrl.isNotBlank()) {
            if (!m3uUrl.startsWith("http://", true) && !m3uUrl.startsWith("https://", true)) {
                m3uError = "M3U URL must start with http:// or https://"
            } else {
                try {
                    val req = Request.Builder().url(m3uUrl).header("User-Agent", "NuvioTank/0.4").build()
                    NetworkClient.httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            m3uError = "Playlist server returned HTTP ${resp.code}"
                        } else {
                            val body = resp.body
                            val contentType = resp.header("Content-Type").orEmpty().lowercase()
                            if (body == null) {
                                m3uError = "Empty playlist response."
                            } else if (contentType.startsWith("video/") && !contentType.contains("mpegurl")) {
                                // User pasted a direct live video stream URL instead of a playlist
                                parsed.add(LiveChannel("Direct Live Stream", "Direct Stream", m3uUrl))
                            } else {
                                parseM3uStream(
                                    reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8), 8192),
                                    sourceUrl = m3uUrl,
                                    out = parsed
                                )
                            }
                        }
                    }
                } catch (oom: OutOfMemoryError) {
                    System.gc()
                    if (parsed.isEmpty()) m3uError = "Playlist too large for 1 GB RAM; partial load aborted."
                } catch (e: Throwable) {
                    m3uError = "Could not load M3U: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }

        // 2. Merge any installed Stremio Live TV ("tv"/"channel") addon catalogs
        for ((addon, cat) in tvAddons) {
            if (parsed.size >= MAX_CHANNELS) break
            runCatching {
                val items = AddonEngine.fetchCatalog(cat.type, cat.id, addon.baseUrl)
                items.take(250).forEach { m ->
                    if (parsed.size < MAX_CHANNELS) {
                        parsed.add(
                            LiveChannel(
                                name = compact(m.name),
                                group = compact("${addon.name}: ${cat.name}"),
                                url = "",
                                logo = m.poster?.let { compact(it) },
                                addonBaseUrl = addon.baseUrl,
                                addonType = cat.type,
                                addonChannelId = m.id
                            )
                        )
                    }
                }
            }
        }

        if (parsed.isNotEmpty()) {
            cachedKey = cacheKey
            cachedChannels = parsed
            LiveTvLoadResult(parsed, null)
        } else {
            LiveTvLoadResult(emptyList(), m3uError)
        }
    }

    private fun parseM3uStream(
        reader: BufferedReader,
        sourceUrl: String,
        out: MutableList<LiveChannel>
    ) {
        val groupRegex = Regex("""group-title="([^"]*)"""")
        val logoRegex = Regex("""tvg-logo="([^"]*)"""")

        var pendingName = ""
        var pendingGroup = "General"
        var pendingLogo: String? = null
        var linesRead = 0

        while (out.size < MAX_CHANNELS) {
            val line = readBoundedLine(reader) ?: break
            linesRead++

            // Guard against raw binary MPEG-TS stream pasted as an M3U URL
            if (linesRead <= 3 && line.indexOf('\u0000') >= 0) {
                out.add(LiveChannel("Direct Live Stream", "Direct Stream", sourceUrl))
                return
            }

            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            // Detect direct single-channel HLS master/media playlist
            if (linesRead <= 12 &&
                (trimmed.startsWith("#EXT-X-STREAM-INF", true) ||
                    trimmed.startsWith("#EXT-X-TARGETDURATION", true))
            ) {
                out.clear()
                out.add(LiveChannel("Direct HLS Stream", "Direct Stream", sourceUrl))
                return
            }

            when {
                trimmed.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val g = groupRegex.find(trimmed)?.groupValues?.get(1)?.trim().orEmpty()
                    pendingGroup = compact(g.ifBlank { "General" })
                    val l = logoRegex.find(trimmed)?.groupValues?.get(1)?.trim().orEmpty()
                    pendingLogo = if (l.startsWith("http", true)) compact(l) else null
                    val n = trimmed.substringAfterLast(",", "").trim()
                    pendingName = compact(n.ifBlank { "Channel ${out.size + 1}" })
                }
                trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> {
                    val name = pendingName.ifBlank { "Channel ${out.size + 1}" }
                    out.add(
                        LiveChannel(
                            name = name,
                            group = pendingGroup,
                            url = compact(trimmed),
                            logo = pendingLogo
                        )
                    )
                    pendingName = ""
                    pendingLogo = null
                }
            }
        }
    }

    private fun readBoundedLine(reader: BufferedReader): String? {
        val sb = StringBuilder(256)
        var ch = reader.read()
        if (ch == -1) return null
        while (ch != -1 && ch != '\n'.code) {
            if (ch != '\r'.code && sb.length < MAX_LINE_CHARS) {
                sb.append(ch.toChar())
            }
            ch = reader.read()
        }
        return sb.toString()
    }
}
