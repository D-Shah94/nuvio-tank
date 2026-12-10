package com.nuvio.tank

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class LiveChannel(
    val name: String,
    val group: String,
    val url: String,
    val logo: String? = null,
    val tvgId: String = "",
    val tvgName: String = "",
    val headers: Map<String, String> = emptyMap(),
    val addonBaseUrl: String? = null,
    val addonType: String? = null,
    val addonChannelId: String? = null,
    val channelKey: String = buildChannelKey(name, url, addonChannelId),
    val normalizedName: String = LiveTvEngine.normalizeName(name),
    val normalizedTvgName: String = if (tvgName.isNotBlank()) LiveTvEngine.normalizeName(tvgName) else ""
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

data class EpgProgramme(
    val title: String,
    val startMs: Long,
    val endMs: Long
) {
    fun timeWindow(): String {
        val fmt = HH_MM_FMT.get() ?: SimpleDateFormat("HH:mm", Locale.getDefault())
        return "${fmt.format(Date(startMs))}–${fmt.format(Date(endMs))}"
    }

    fun progressPercent(nowMs: Long = System.currentTimeMillis()): Int {
        val dur = (endMs - startMs).coerceAtLeast(1L)
        return (((nowMs - startMs) * 100L) / dur).toInt().coerceIn(0, 100)
    }

    companion object {
        private val HH_MM_FMT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
        }
    }
}

data class EpgNowNext(
    val now: EpgProgramme? = null,
    val next: EpgProgramme? = null
)

data class EpgLoadResult(
    val matchedChannels: Int,
    val sourceLabel: String = "",
    val errorMessage: String? = null
)

object LiveTvEngine {
    private const val MAX_CHANNELS = 15_000
    private const val MAX_LINE_CHARS = 8192
    private const val MAX_RAW_LINE_SCAN = 65_536
    private const val EPG_CACHE_TTL_MS = 30L * 60_000L
    private const val MAX_EPG_PROGRAMMES = 40_000

    private var cachedKey: String = ""
    private var cachedChannels: List<LiveChannel> = emptyList()

    // Auto-detected from #EXTM3U x-tvg-url="..." / url-tvg="..." (e.g. m3u4u.com)
    @Volatile
    var detectedM3uEpgUrls: List<String> = emptyList()
        private set

    // Lightweight in-memory XMLTV window cache ([now - 15m, now + 4h] for loaded channels)
    @Volatile
    private var cachedEpgUrlsKey: String = ""
    @Volatile
    private var epgLoadedAtMs: Long = 0L
    @Volatile
    private var epgByChannelId: Map<String, List<EpgProgramme>> = emptyMap()
    @Volatile
    private var epgNameToId: Map<String, String> = emptyMap()

    fun clearCache() {
        cachedKey = ""
        cachedChannels = emptyList()
        detectedM3uEpgUrls = emptyList()
        cachedEpgUrlsKey = ""
        epgLoadedAtMs = 0L
        epgByChannelId = emptyMap()
        epgNameToId = emptyMap()
    }

    private val NORM_TAG_REGEX = Regex("\\b(uhd|fhd|hd|sd|4k|hevc|raw|vip|uk|us)\\b")
    private val NORM_NON_ALNUM_REGEX = Regex("[^a-z0-9]")

    private fun compact(value: String): String = String(value.toCharArray())

    fun normalizeName(raw: String): String =
        raw.lowercase()
            .replace(NORM_TAG_REGEX, "")
            .replace(NORM_NON_ALNUM_REGEX, "")

    fun getNowNext(channel: LiveChannel): EpgNowNext {
        if (epgByChannelId.isEmpty()) return EpgNowNext()
        val nowMs = System.currentTimeMillis()
        val idCandidates = buildList(5) {
            if (channel.tvgId.isNotBlank()) add(channel.tvgId.trim().lowercase())
            val nTvg = channel.normalizedTvgName
            if (nTvg.isNotBlank()) {
                epgNameToId[nTvg]?.let { add(it) }
                add(nTvg)
            }
            val normName = channel.normalizedName
            if (normName.isNotBlank()) {
                epgNameToId[normName]?.let { add(it) }
                add(normName)
            }
        }

        val progs = idCandidates.firstNotNullOfOrNull { epgByChannelId[it] } ?: return EpgNowNext()
        val current = progs.firstOrNull { nowMs in it.startMs until it.endMs }
        val upcoming = progs.firstOrNull { it.startMs >= (current?.endMs ?: nowMs) }
        return EpgNowNext(current, upcoming)
    }

    suspend fun loadEpgIfConfigured(
        context: Context,
        channels: List<LiveChannel> = cachedChannels,
        forceRefresh: Boolean = false
    ): EpgLoadResult = withContext(Dispatchers.IO) {
        val manualUrl = TankStorage.getEpgUrl(context).trim()
        val urlsToTry: List<String> = when {
            manualUrl.startsWith("http://", true) || manualUrl.startsWith("https://", true) ->
                manualUrl.split(",").map { it.trim() }.filter { it.startsWith("http", true) }
            detectedM3uEpgUrls.isNotEmpty() -> detectedM3uEpgUrls.take(2)
            else -> emptyList()
        }

        if (urlsToTry.isEmpty()) {
            return@withContext EpgLoadResult(0, "", "No EPG URL in M3U header or Companion setup")
        }

        val urlsKey = urlsToTry.joinToString("|")
        val sourceLabel = if (manualUrl.isNotBlank()) "Custom EPG" else "M3U Header EPG"
        val now = System.currentTimeMillis()
        if (!forceRefresh && urlsKey == cachedEpgUrlsKey &&
            epgByChannelId.isNotEmpty() && (now - epgLoadedAtMs) < EPG_CACHE_TTL_MS
        ) {
            return@withContext EpgLoadResult(epgByChannelId.size, sourceLabel, null)
        }

        // Build lookup sets from loaded channels so huge multi-country XMLTV files only keep relevant entries
        val wantedIds = HashSet<String>()
        val wantedNormNames = HashSet<String>()
        channels.forEach { ch ->
            if (ch.tvgId.isNotBlank()) wantedIds.add(ch.tvgId.trim().lowercase())
            if (ch.tvgName.isNotBlank()) {
                normalizeName(ch.tvgName).takeIf { it.length >= 2 }?.let { wantedNormNames.add(it) }
            }
            normalizeName(ch.name).takeIf { it.length >= 2 }?.let { wantedNormNames.add(it) }
        }
        val filterByChannels = wantedIds.isNotEmpty() || wantedNormNames.isNotEmpty()

        val windowStart = now - (15L * 60_000L)
        val windowEnd = now + (4L * 3_600_000L)

        val nameMap = HashMap<String, String>()
        val matchedEpgIds = HashSet<String>()
        val progMap = HashMap<String, MutableList<EpgProgramme>>()
        var totalProgs = 0
        var lastError: String? = null

        for (epgUrl in urlsToTry) {
            if (totalProgs >= MAX_EPG_PROGRAMMES) break
            try {
                val req = Request.Builder()
                    .url(epgUrl)
                    .header("User-Agent", "NuvioTank/0.8")
                    .build()

                NetworkClient.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastError = "EPG HTTP ${resp.code}"
                        return@use
                    }
                    val rawBody = resp.body?.byteStream() ?: return@use
                    val buffered = BufferedInputStream(rawBody, 16 * 1024)
                    val inputStream: InputStream = when {
                        isGzipStream(buffered, epgUrl, resp.header("Content-Type")) -> {
                            GZIPInputStream(buffered, 16 * 1024)
                        }
                        isZipStream(buffered, epgUrl, resp.header("Content-Type")) -> {
                            val zis = ZipInputStream(buffered)
                            var entry = zis.nextEntry
                            while (entry != null && (entry.isDirectory || (!entry.name.endsWith(".xml", true) && !entry.name.endsWith(".xmltv", true)))) {
                                entry = zis.nextEntry
                            }
                            if (entry == null) {
                                lastError = "ZIP archive contained no .xml EPG file"
                                zis.close()
                                return@use
                            }
                            zis
                        }
                        else -> buffered
                    }

                    inputStream.use { xmlStream ->
                        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
                        val parser = factory.newPullParser()
                        parser.setInput(xmlStream, "UTF-8")

                        var curChannelId = ""
                        var curProgChannel = ""
                        var curProgStart = -1L
                        var curProgEnd = -1L
                        var curProgTitle = ""
                        var inValidProg = false

                        var event = parser.eventType
                        while (event != XmlPullParser.END_DOCUMENT && totalProgs < MAX_EPG_PROGRAMMES) {
                            when (event) {
                                XmlPullParser.START_TAG -> {
                                    when (parser.name) {
                                        "channel" -> {
                                            curChannelId = parser.getAttributeValue(null, "id").orEmpty().trim().lowercase()
                                            if (curChannelId.isNotBlank() && (!filterByChannels || curChannelId in wantedIds)) {
                                                matchedEpgIds.add(compact(curChannelId))
                                            }
                                        }
                                        "display-name" -> {
                                            if (curChannelId.isNotBlank()) {
                                                val dn = runCatching { parser.nextText() }.getOrDefault("")
                                                val norm = normalizeName(dn)
                                                if (norm.isNotBlank() && (!filterByChannels || norm in wantedNormNames)) {
                                                    val cid = compact(curChannelId)
                                                    if (!nameMap.containsKey(norm)) nameMap[compact(norm)] = cid
                                                    matchedEpgIds.add(cid)
                                                }
                                            }
                                        }
                                        "programme" -> {
                                            val ch = parser.getAttributeValue(null, "channel").orEmpty().trim().lowercase()
                                            val channelRelevant = !filterByChannels ||
                                                ch in wantedIds ||
                                                ch in matchedEpgIds ||
                                                normalizeName(ch) in wantedNormNames

                                            if (ch.isNotBlank() && channelRelevant) {
                                                val st = parseXmltvTimeMs(parser.getAttributeValue(null, "start"))
                                                val sp = parseXmltvTimeMs(parser.getAttributeValue(null, "stop"))
                                                inValidProg = st > 0L && sp > st && sp >= windowStart && st <= windowEnd
                                                if (inValidProg) {
                                                    curProgChannel = ch
                                                    curProgStart = st
                                                    curProgEnd = sp
                                                    curProgTitle = ""
                                                }
                                            } else {
                                                inValidProg = false
                                            }
                                        }
                                        "title" -> {
                                            if (inValidProg && curProgTitle.isEmpty()) {
                                                curProgTitle = runCatching { parser.nextText().trim() }.getOrDefault("")
                                            }
                                        }
                                    }
                                }
                                XmlPullParser.END_TAG -> {
                                    when (parser.name) {
                                        "channel" -> curChannelId = ""
                                        "programme" -> {
                                            if (inValidProg && curProgTitle.isNotBlank()) {
                                                val list = progMap.getOrPut(compact(curProgChannel)) { ArrayList(4) }
                                                if (list.size < 6) {
                                                    list.add(EpgProgramme(compact(curProgTitle), curProgStart, curProgEnd))
                                                    totalProgs++
                                                }
                                            }
                                            inValidProg = false
                                        }
                                    }
                                }
                            }
                            event = parser.next()
                        }
                    }
                }
            } catch (oom: OutOfMemoryError) {
                System.gc()
                lastError = "EPG file exceeded RAM; partial guide loaded"
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }

        progMap.values.forEach { it.sortBy { p -> p.startMs } }
        cachedEpgUrlsKey = urlsKey
        epgLoadedAtMs = System.currentTimeMillis()
        epgByChannelId = progMap
        epgNameToId = nameMap
        EpgLoadResult(progMap.size, sourceLabel, if (progMap.isEmpty()) lastError else null)
    }

    private fun isGzipStream(stream: BufferedInputStream, url: String, contentType: String?): Boolean {
        stream.mark(4)
        val b0 = stream.read()
        val b1 = stream.read()
        stream.reset()
        if (b0 == 0x1f && b1 == 0x8b) return true
        val ct = contentType.orEmpty().lowercase()
        return url.lowercase().endsWith(".gz") || ct.contains("gzip")
    }

    private fun isZipStream(stream: BufferedInputStream, url: String, contentType: String?): Boolean {
        stream.mark(4)
        val b0 = stream.read()
        val b1 = stream.read()
        stream.reset()
        if (b0 == 0x50 && b1 == 0x4b) return true // PKZIP header
        val ct = contentType.orEmpty().lowercase()
        return url.lowercase().endsWith(".zip") || ct.contains("application/zip")
    }

    private fun parseXmltvTimeMs(raw: String?): Long {
        if (raw.isNullOrBlank() || raw.length < 14) return -1L
        val year = raw.substring(0, 4).toIntOrNull() ?: return -1L
        val month = raw.substring(4, 6).toIntOrNull() ?: return -1L
        val day = raw.substring(6, 8).toIntOrNull() ?: return -1L
        val hour = raw.substring(8, 10).toIntOrNull() ?: return -1L
        val min = raw.substring(10, 12).toIntOrNull() ?: return -1L
        val sec = raw.substring(12, 14).toIntOrNull() ?: 0

        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(year, (month - 1).coerceIn(0, 11), day, hour, min, sec)
        var utcMs = cal.timeInMillis

        val tzIdx = raw.indexOfAny(charArrayOf('+', '-'), startIndex = 14)
        if (tzIdx >= 14 && tzIdx + 5 <= raw.length) {
            val sign = if (raw[tzIdx] == '-') -1 else 1
            val offH = raw.substring(tzIdx + 1, tzIdx + 3).toIntOrNull() ?: 0
            val offM = raw.substring(tzIdx + 3, tzIdx + 5).toIntOrNull() ?: 0
            val offsetMs = sign * ((offH * 60L + offM) * 60_000L)
            utcMs -= offsetMs
        }
        return utcMs
    }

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
        val groupPool = HashMap<String, String>()
        val errors = mutableListOf<String>()
        val foundHeaderEpgUrls = LinkedHashSet<String>()

        fun internGroup(raw: String): String {
            val clean = raw.trim().ifBlank { "General" }
            return groupPool.getOrPut(clean) { compact(clean) }
        }

        if (xtream != null && xtream.isValid) {
            loadXtreamLiveChannels(xtream, parsed, ::internGroup)?.let { errors.add(it) }
        }

        if (m3uUrl.isNotBlank() && parsed.size < MAX_CHANNELS) {
            if (!m3uUrl.startsWith("http://", true) && !m3uUrl.startsWith("https://", true)) {
                errors.add("M3U URL must start with http:// or https://")
            } else {
                try {
                    val req = Request.Builder().url(m3uUrl).header("User-Agent", "NuvioTank/0.7").build()
                    NetworkClient.httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            errors.add("M3U server returned HTTP ${resp.code}")
                        } else {
                            val body = resp.body
                            val contentType = resp.header("Content-Type").orEmpty().lowercase()
                            if (body == null) {
                                errors.add("Empty M3U playlist response.")
                            } else if (contentType.startsWith("video/") && !contentType.contains("mpegurl")) {
                                parsed.add(LiveChannel("Direct Live Stream", internGroup("Direct Stream"), m3uUrl))
                            } else {
                                parseM3uStream(
                                    reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8), 16 * 1024),
                                    sourceUrl = m3uUrl,
                                    out = parsed,
                                    internGroup = ::internGroup,
                                    foundEpgUrls = foundHeaderEpgUrls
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

        for ((addon, cat) in tvAddons) {
            if (parsed.size >= MAX_CHANNELS) break
            runCatching {
                val items = AddonEngine.fetchCatalog(cat.type, cat.id, addon.baseUrl)
                val grp = internGroup("${addon.name}: ${cat.name}")
                items.take(250).forEach { m ->
                    if (parsed.size < MAX_CHANNELS) {
                        parsed.add(
                            LiveChannel(
                                name = compact(m.name),
                                group = grp,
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

        detectedM3uEpgUrls = foundHeaderEpgUrls.toList()

        if (parsed.isNotEmpty()) {
            cachedKey = cacheKey
            cachedChannels = parsed
            LiveTvLoadResult(parsed, null)
        } else {
            LiveTvLoadResult(emptyList(), errors.joinToString(" • ").ifBlank { null })
        }
    }

    private fun loadXtreamLiveChannels(
        xtream: XtreamConfig,
        out: MutableList<LiveChannel>,
        internGroup: (String) -> String
    ): String? {
        val base = xtream.normalizedBase
        val encUser = URLEncoder.encode(xtream.username.trim(), "UTF-8")
        val encPass = URLEncoder.encode(xtream.password.trim(), "UTF-8")

        val categories = HashMap<String, String>()
        runCatching {
            val catUrl = "$base/player_api.php?username=$encUser&password=$encPass&action=get_live_categories"
            val req = Request.Builder().url(catUrl).header("User-Agent", "NuvioTank/0.7").build()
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
                            categories[compact(catId)] = internGroup(catName)
                        }
                    }
                    reader.endArray()
                }
            }
        }

        return try {
            val streamsUrl = "$base/player_api.php?username=$encUser&password=$encPass&action=get_live_streams"
            val req = Request.Builder().url(streamsUrl).header("User-Agent", "NuvioTank/0.7").build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return "Xtream server returned HTTP ${resp.code}"
                val stream = resp.body?.byteStream() ?: return "Empty Xtream response"
                JsonReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.isLenient = true
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                        return "Xtream login failed or returned no live channels"
                    }
                    reader.beginArray()
                    val fallbackGrp = internGroup("Xtream Live")
                    while (reader.hasNext() && out.size < MAX_CHANNELS) {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                            reader.skipValue()
                            continue
                        }
                        var name = ""
                        var streamId = ""
                        var categoryId = ""
                        var logo = ""
                        var epgId = ""
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "name" -> name = readScalarAsString(reader)
                                "stream_id" -> streamId = readScalarAsString(reader)
                                "category_id" -> categoryId = readScalarAsString(reader)
                                "stream_icon" -> logo = readScalarAsString(reader)
                                "epg_channel_id" -> epgId = readScalarAsString(reader)
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()

                        if (streamId.isNotBlank()) {
                            val cleanName = compact(name.trim().ifBlank { "Channel $streamId" })
                            val group = categories[categoryId] ?: fallbackGrp
                            val playUrl = compact("$base/live/$encUser/$encPass/$streamId.ts")
                            val cleanLogo = if (logo.startsWith("http", true)) compact(logo) else null
                            out.add(
                                LiveChannel(
                                    name = cleanName,
                                    group = group,
                                    url = playUrl,
                                    logo = cleanLogo,
                                    tvgId = compact(epgId.trim()),
                                    tvgName = cleanName
                                )
                            )
                        }
                    }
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
        out: MutableList<LiveChannel>,
        internGroup: (String) -> String,
        foundEpgUrls: MutableSet<String>
    ) {
        val groupRegex = Regex("""group-title="([^"]*)"""")
        val logoRegex = Regex("""tvg-logo="([^"]*)"""")
        val tvgIdRegex = Regex("""tvg-id="([^"]*)"""")
        val tvgNameRegex = Regex("""tvg-name="([^"]*)"""")
        val headerEpgRegex = Regex("""(?:x-tvg-url|url-tvg)="([^"]+)"""", RegexOption.IGNORE_CASE)

        var pendingName = ""
        var pendingGroup = internGroup("General")
        var pendingLogo: String? = null
        var pendingTvgId = ""
        var pendingTvgName = ""
        var pendingHeaders = LinkedHashMap<String, String>()
        var linesRead = 0

        while (out.size < MAX_CHANNELS) {
            val line = readBoundedLine(reader) ?: break
            linesRead++

            if (linesRead <= 3 && line.indexOf('\u0000') >= 0) {
                out.add(LiveChannel("Direct Live Stream", internGroup("Direct Stream"), sourceUrl))
                return
            }

            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            // Extract embedded EPG URLs from #EXTM3U header (used by m3u4u.com and most IPTV editors)
            if (linesRead <= 5 && trimmed.startsWith("#EXTM3U", ignoreCase = true)) {
                headerEpgRegex.findAll(trimmed).forEach { match ->
                    match.groupValues[1].split(",").forEach { rawEpg ->
                        val clean = rawEpg.trim()
                        if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
                            foundEpgUrls.add(compact(clean))
                        }
                    }
                }
                continue
            }

            if (linesRead <= 12 &&
                (trimmed.startsWith("#EXT-X-STREAM-INF", true) ||
                    trimmed.startsWith("#EXT-X-TARGETDURATION", true))
            ) {
                out.clear()
                out.add(LiveChannel("Direct HLS Stream", internGroup("Direct Stream"), sourceUrl))
                return
            }

            when {
                trimmed.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val g = groupRegex.find(trimmed)?.groupValues?.get(1)?.trim().orEmpty()
                    pendingGroup = internGroup(g)
                    val l = logoRegex.find(trimmed)?.groupValues?.get(1)?.trim().orEmpty()
                    pendingLogo = if (l.startsWith("http", true)) compact(l) else null
                    val tid = tvgIdRegex.find(trimmed)?.groupValues?.get(1)?.trim().orEmpty()
                    pendingTvgId = if (tid.isNotBlank()) compact(tid) else ""
                    val tname = tvgNameRegex.find(trimmed)?.groupValues?.get(1)?.trim().orEmpty()
                    pendingTvgName = if (tname.isNotBlank()) compact(tname) else ""
                    val n = trimmed.substringAfterLast(",", "").trim()
                    pendingName = compact(n.ifBlank { pendingTvgName.ifBlank { "Channel ${out.size + 1}" } })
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
                            tvgId = pendingTvgId,
                            tvgName = pendingTvgName,
                            headers = mergedHeaders
                        )
                    )
                    pendingName = ""
                    pendingLogo = null
                    pendingTvgId = ""
                    pendingTvgName = ""
                    if (pendingHeaders.isNotEmpty()) pendingHeaders = LinkedHashMap()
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
            if (scanned > MAX_RAW_LINE_SCAN) return null
            if (ch != '\r'.code && sb.length < MAX_LINE_CHARS) {
                sb.append(ch.toChar())
            }
            ch = reader.read()
        }
        return sb.toString()
    }
}
