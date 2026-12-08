package com.nuvio.tank

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URLDecoder
import java.net.URLEncoder

data class LiveChannel(
    val name: String,
    val group: String,
    val url: String,
    val logo: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val addonBaseUrl: String? = null,
    val addonType: String? = null,
    val addonChannelId: String? = null,
    val channelKey: String = buildChannelKey(name, url, addonChannelId)
) {
    companion object {
        fun buildChannelKey(name: String, url: String, addonChannelId: String?): String {
            val anchor = (addonChannelId ?: url.substringBefore("?").substringBefore("|")).trim()
            return "${name.trim().lowercase()}|${anchor.hashCode()}"
        }
    }
}

data class LiveTvLoadResult(
    val channels: List<LiveChannel>,
    val errorMessage: String? = null
)

object LiveTvEngine {
    private const val MAX_CHANNELS = 3000
    private const val MAX_LINE_CHARS = 8192
    private const val MAX_RAW_LINE_SCAN = 65_536 // Abort if a single line has >64 KB with no newline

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
        val xtream = TankStorage.getXtreamConfig(context)
        val tvAddons = TankStorage.getAddons(context)
            .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA }
            .flatMap { addon ->
                addon.catalogs
                    .filter { it.type == "tv" || it.type == "channel" }
                    .map { addon to it }
            }

        val xtKey = xtream?.let { "${it.normalizedBase}|${it.username}" } ?: ""
        val cacheKey = "$m3uUrl|$xtKey|${tvAddons.joinToString(",") { "${it.first.manifestUrl}:${it.second.id}" }}"
        if (!forceRefresh && cacheKey == cachedKey && cachedChannels.isNotEmpty()) {
            return@withContext LiveTvLoadResult(cachedChannels, null)
        }

        val parsed = mutableListOf<LiveChannel>()
        val errors = mutableListOf<String>()

        // 1. Xtream Codes Fast Streaming JSON API (loads only Live TV channels, ~10x faster than huge M3U dumps)
        if (xtream != null && xtream.isValid) {
            loadXtreamLiveChannels(xtream, parsed)?.let { errors.add(it) }
        }

        // 2. User's M3U Playlist (if configured)
        if (m3uUrl.isNotBlank() && parsed.size < MAX_CHANNELS) {
            if (!m3uUrl.startsWith("http://", true) && !m3uUrl.startsWith("https://", true)) {
                errors.add("M3U URL must start with http:// or https://")
            } else {
                try {
                    val req = Request.Builder().url(m3uUrl).header("User-Agent", "NuvioTank/0.5").build()
                    NetworkClient.httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            errors.add("M3U server returned HTTP ${resp.code}")
                        } else {
                            val body = resp.body
                            val contentType = resp.header("Content-Type").orEmpty().lowercase()
                            if (body == null) {
                                errors.add("Empty M3U playlist response.")
                            } else if (contentType.startsWith("video/") && !contentType.contains("mpegurl")) {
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
                    if (parsed.isEmpty()) errors.add("Playlist too large for 1 GB RAM; partial load aborted.")
                } catch (e: Throwable) {
                    errors.add("Could not load M3U: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }

        // 3. Installed Stremio Live TV ("tv" / "channel") addon catalogs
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
            LiveTvLoadResult(emptyList(), errors.joinToString(" • ").ifBlank { null })
        }
    }

    /**
     * Streams Xtream Codes JSON via android.util.JsonReader (~8 KB memory footprint even on 20k-channel providers).
     */
    private fun loadXtreamLiveChannels(
        xtream: XtreamConfig,
        out: MutableList<LiveChannel>
    ): String? {
        val base = xtream.normalizedBase
        val encUser = URLEncoder.encode(xtream.username.trim(), "UTF-8")
        val encPass = URLEncoder.encode(xtream.password.trim(), "UTF-8")

        // Step A: Category ID -> Name map
        val categories = HashMap<String, String>()
        runCatching {
            val catUrl = "$base/player_api.php?username=$encUser&password=$encPass&action=get_live_categories"
            val req = Request.Builder().url(catUrl).header("User-Agent", "NuvioTank/0.5").build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val stream = resp.body?.byteStream() ?: return@use
                JsonReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.isLenient = true
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) return@use
                    reader.beginArray()
                    while (reader.hasNext()) {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                            reader.skipValue()
                            continue
                        }
                        var catId = ""
                        var catName = ""
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "category_id" -> catId = readScalarAsString(reader)
                                "category_name" -> catName = readScalarAsString(reader)
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        if (catId.isNotBlank() && catName.isNotBlank()) {
                            categories[compact(catId)] = compact(catName)
                        }
                    }
                    reader.endArray()
                }
            }
        }

        // Step B: Stream live channels array one object at a time
        return try {
            val streamsUrl = "$base/player_api.php?username=$encUser&password=$encPass&action=get_live_streams"
            val req = Request.Builder().url(streamsUrl).header("User-Agent", "NuvioTank/0.5").build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return "Xtream server returned HTTP ${resp.code}"
                val stream = resp.body?.byteStream() ?: return "Empty Xtream response"
                JsonReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.isLenient = true
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                        return "Xtream login failed or returned no live channels"
                    }
                    reader.beginArray()
                    while (reader.hasNext() && out.size < MAX_CHANNELS) {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                            reader.skipValue()
                            continue
                        }
                        var name = ""
                        var streamId = ""
                        var categoryId = ""
                        var logo = ""
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "name" -> name = readScalarAsString(reader)
                                "stream_id" -> streamId = readScalarAsString(reader)
                                "category_id" -> categoryId = readScalarAsString(reader)
                                "stream_icon" -> logo = readScalarAsString(reader)
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()

                        if (streamId.isNotBlank()) {
                            val cleanName = compact(name.trim().ifBlank { "Channel $streamId" })
                            val group = categories[categoryId] ?: "Xtream Live"
                            val playUrl = compact("$base/live/$encUser/$encPass/$streamId.ts")
                            val cleanLogo = if (logo.startsWith("http", true)) compact(logo) else null
                            out.add(
                                LiveChannel(
                                    name = cleanName,
                                    group = group,
                                    url = playUrl,
                                    logo = cleanLogo
                                )
                            )
                        }
                    }
                    // Do not exhaust remaining array if capped; closing stream terminates cleanly
                }
                null
            }
        } catch (oom: OutOfMemoryError) {
            System.gc()
            if (out.isEmpty()) "Xtream channel list exceeded RAM limit" else null
        } catch (e: Throwable) {
            "Xtream error: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun readScalarAsString(reader: JsonReader): String {
        return when (reader.peek()) {
            JsonToken.STRING -> reader.nextString()
            JsonToken.NUMBER -> reader.nextString()
            JsonToken.BOOLEAN -> reader.nextBoolean().toString()
            JsonToken.NULL -> {
                reader.nextNull()
                ""
            }
            else -> {
                reader.skipValue()
                ""
            }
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
        var pendingHeaders = LinkedHashMap<String, String>()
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

                trimmed.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val opt = trimmed.substringAfter(":").trim()
                    val eqIdx = opt.indexOf('=')
                    if (eqIdx > 0) {
                        val k = opt.substring(0, eqIdx).trim().lowercase()
                        val v = compact(opt.substring(eqIdx + 1).trim())
                        if (v.isNotBlank()) {
                            when (k) {
                                "http-user-agent" -> pendingHeaders["User-Agent"] = v
                                "http-referrer", "http-referer" -> pendingHeaders["Referer"] = v
                                "http-origin" -> pendingHeaders["Origin"] = v
                            }
                        }
                    }
                }

                trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> {
                    val (cleanUrl, pipeHeaders) = splitPipeHeaders(trimmed)
                    val mergedHeaders = if (pendingHeaders.isEmpty() && pipeHeaders.isEmpty()) {
                        emptyMap()
                    } else {
                        LinkedHashMap<String, String>().apply {
                            putAll(pendingHeaders)
                            putAll(pipeHeaders)
                        }
                    }
                    val name = pendingName.ifBlank { "Channel ${out.size + 1}" }
                    out.add(
                        LiveChannel(
                            name = name,
                            group = pendingGroup,
                            url = compact(cleanUrl),
                            logo = pendingLogo,
                            headers = mergedHeaders
                        )
                    )
                    pendingName = ""
                    pendingLogo = null
                    pendingHeaders = LinkedHashMap()
                }
            }
        }
    }

    private fun splitPipeHeaders(rawUrl: String): Pair<String, Map<String, String>> {
        val pipeIdx = rawUrl.indexOf('|')
        if (pipeIdx <= 0) return rawUrl to emptyMap()
        val baseUrl = rawUrl.substring(0, pipeIdx).trim()
        val headerPart = rawUrl.substring(pipeIdx + 1).trim()
        val map = LinkedHashMap<String, String>()
        headerPart.split("&").forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val rawKey = pair.substring(0, eq).trim()
                val rawVal = pair.substring(eq + 1).trim()
                val key = when (rawKey.lowercase()) {
                    "user-agent" -> "User-Agent"
                    "referer", "referrer" -> "Referer"
                    "origin" -> "Origin"
                    "cookie" -> "Cookie"
                    "authorization" -> "Authorization"
                    else -> compact(rawKey)
                }
                val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
                if (key.isNotBlank() && decoded.isNotBlank()) {
                    map[key] = compact(decoded)
                }
            }
        }
        return baseUrl to map
    }

    private fun readBoundedLine(reader: BufferedReader): String? {
        val sb = StringBuilder(256)
        var ch = reader.read()
        if (ch == -1) return null
        var scanned = 0
        while (ch != -1 && ch != '\n'.code) {
            scanned++
            if (scanned > MAX_RAW_LINE_SCAN) return null // Abort huge newline-less/binary payload
            if (ch != '\r'.code && sb.length < MAX_LINE_CHARS) {
                sb.append(ch.toChar())
            }
            ch = reader.read()
        }
        return sb.toString()
    }
}
