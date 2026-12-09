package com.nuvio.tank

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class MetaItem(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val background: String? = null,
    val description: String = "",
    val releaseInfo: String = "",
    val imdbRating: String = "",
    val runtime: String = "",
    val genres: List<String> = emptyList(),
    val trailerYtId: String? = null,
    val cast: List<String> = emptyList(),
    val director: String = "",
    val imdbId: String? = null,
    val originalLanguage: String = "",
    val country: String = ""
)

data class EpisodeItem(
    val id: String,
    val title: String,
    val season: Int,
    val episode: Int,
    val overview: String = "",
    val released: String = ""
)

data class MetaDetail(
    val meta: MetaItem,
    val episodes: List<EpisodeItem>
)

data class StreamItem(
    val addonName: String,
    val title: String,
    val url: String?,
    val externalUrl: String?,
    val headers: Map<String, String>,
    val resolution: String = "",
    val codec: String = "",
    val audio: String = "",
    val sizeText: String = "",
    val sizeBytes: Long = 0L,
    val tankFriendly: Boolean = true,
    val compatNote: String = "",
    val compatScore: Int = 50,
    val audioUrl: String? = null,
    val languageBadge: String = "",
    val ytId: String? = null,
    val isYouTube: Boolean = false,
    val trashTier: String = "",
    val isLastUsed: Boolean = false
)

data class ExternalSubtitle(
    val id: String,
    val lang: String,
    val url: String,
    val addonName: String
)

object AddonEngine {

    private suspend fun getJson(url: String, timeoutSec: Long = 20L): JSONObject? = withContext(Dispatchers.IO) {
        runCatching {
            val client = if (timeoutSec == 20L) {
                NetworkClient.httpClient
            } else {
                NetworkClient.httpClient.newBuilder()
                    .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                    .readTimeout(timeoutSec, TimeUnit.SECONDS)
                    .build()
            }
            val req = Request.Builder().url(url).header("User-Agent", "NuvioTank/0.8").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string()?.let { JSONObject(it) }
            }
        }.getOrNull()
    }

    private fun enc(value: String): String =
        URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")

    fun streamFingerprint(stream: StreamItem): String {
        val coreTitle = stream.title.lowercase()
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
            .take(64)
        return "${stream.addonName.lowercase()}|${stream.resolution}|${stream.codec}|${stream.sizeText}|$coreTitle"
    }

    fun isLikelyUnreleased(releaseInfo: String): Boolean {
        val raw = releaseInfo.trim()
        if (raw.isBlank()) return false
        val nowMs = System.currentTimeMillis()
        if (raw.length >= 10 && raw[4] == '-' && raw[7] == '-') {
            val parsed = runCatching {
                SimpleDateFormat("yyyy-MM-dd", Locale.US)
                    .apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .parse(raw.take(10))?.time
            }.getOrNull()
            if (parsed != null) return parsed > nowMs
        }
        val startYear = Regex("^(\\d{4})").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        return startYear > currentYear
    }

    fun parseRuntimeMs(runtime: String): Long {
        if (runtime.isBlank()) return 0L
        val lower = runtime.lowercase()
        val hm = Regex("(\\d+)\\s*h(?:ours?|rs?)?\\s*(\\d+)?\\s*m?").find(lower)
        if (hm != null) {
            val h = hm.groupValues[1].toLongOrNull() ?: 0L
            val m = hm.groupValues[2].toLongOrNull() ?: 0L
            val totalMin = (h * 60L) + m
            if (totalMin > 0L) return totalMin * 60_000L
        }
        val mOnly = Regex("(\\d+)\\s*min").find(lower)?.groupValues?.get(1)?.toLongOrNull()
            ?: Regex("^\\s*(\\d+)\\s*$").find(lower)?.groupValues?.get(1)?.toLongOrNull()
        return if (mOnly != null && mOnly > 0L) mOnly * 60_000L else 0L
    }

    suspend fun probeFirstAliveStreamIndex(
        streams: List<StreamItem>,
        maxCandidates: Int = 3
    ): Int = coroutineScope {
        val candidates = streams.mapIndexedNotNull { idx, s ->
            val u = s.url ?: return@mapIndexedNotNull null
            idx to (u to s.headers)
        }.take(maxCandidates)

        if (candidates.size <= 1) return@coroutineScope candidates.firstOrNull()?.first ?: 0

        val fastClient = NetworkClient.httpClient.newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()

        val results = candidates.map { (idx, pair) ->
            async(Dispatchers.IO) {
                val (url, headers) = pair
                val alive = runCatching {
                    val reqBuilder = Request.Builder()
                        .url(url)
                        .header("Range", "bytes=0-0")
                        .header("User-Agent", "NuvioTank/0.8")
                    headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                    fastClient.newCall(reqBuilder.build()).execute().use { resp ->
                        resp.code in 200..299 || resp.code == 405 || resp.code == 416
                    }
                }.getOrDefault(false)
                idx to alive
            }
        }.awaitAll()

        results.firstOrNull { it.second }?.first ?: candidates.first().first
    }

    private fun parseMetaArray(metas: JSONArray?, fallbackType: String): List<MetaItem> {
        if (metas == null) return emptyList()
        val result = mutableListOf<MetaItem>()
        for (i in 0 until metas.length()) {
            val m = metas.optJSONObject(i) ?: continue
            val id = m.optString("id")
            if (id.isBlank()) continue
            val genres = mutableListOf<String>()
            val gArr = m.optJSONArray("genres")
            if (gArr != null) {
                for (g in 0 until gArr.length()) {
                    gArr.optString(g).takeIf { it.isNotBlank() }?.let { genres.add(it) }
                }
            }
            result.add(
                MetaItem(
                    id = id,
                    type = m.optString("type", fallbackType),
                    name = m.optString("name", "Untitled"),
                    poster = m.optString("poster").takeIf { it.isNotBlank() },
                    background = m.optString("background").takeIf { it.isNotBlank() },
                    description = m.optString("description", ""),
                    releaseInfo = m.optString("releaseInfo", m.optString("year", m.optString("released", ""))),
                    imdbRating = m.optString("imdbRating", ""),
                    runtime = m.optString("runtime", ""),
                    genres = genres,
                    originalLanguage = m.optString("original_language", m.optString("language", "")),
                    country = m.optString("country", "")
                )
            )
        }
        return result
    }

    suspend fun fetchCatalog(
        type: String,
        catalogId: String = "top",
        baseUrl: String = TankStorage.DEFAULT_CINEMETA.removeSuffix("/manifest.json"),
        genre: String? = null,
        searchQuery: String? = null,
        skip: Int = 0,
        timeoutSec: Long = 20L
    ): List<MetaItem> {
        val extras = mutableListOf<String>()
        if (!searchQuery.isNullOrBlank()) {
            extras.add("search=${enc(searchQuery)}")
        } else if (!genre.isNullOrBlank() && genre != "Popular" && genre != "All") {
            extras.add("genre=${enc(genre)}")
        }
        if (skip > 0) {
            extras.add("skip=$skip")
        }

        val url = if (extras.isEmpty()) {
            "$baseUrl/catalog/$type/$catalogId.json"
        } else {
            "$baseUrl/catalog/$type/$catalogId/${extras.joinToString("&")}.json"
        }

        val json = getJson(url, timeoutSec = timeoutSec) ?: return emptyList()
        return parseMetaArray(json.optJSONArray("metas"), type)
    }

    suspend fun fetchMeta(type: String, id: String): MetaDetail? {
        val base = TankStorage.DEFAULT_CINEMETA.removeSuffix("/manifest.json")
        val json = getJson("$base/meta/$type/${enc(id)}.json", timeoutSec = 10L) ?: return null
        return parseMetaDetail(json, type, id)
    }

    suspend fun fetchMeta(context: Context, type: String, id: String): MetaDetail? {
        val cinemetaBase = TankStorage.DEFAULT_CINEMETA.removeSuffix("/manifest.json")
        val addons = TankStorage.getAddons(context)
            .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA }
        val metaAddonBases = addons.filter { it.hasMeta }.map { it.baseUrl }
        val catalogAddonBases = addons.filter { !it.hasMeta && it.catalogs.isNotEmpty() }.map { it.baseUrl }

        val candidates = if (id.startsWith("tt", ignoreCase = true)) {
            (listOf(cinemetaBase) + metaAddonBases).distinct()
        } else {
            (metaAddonBases + catalogAddonBases + listOf(cinemetaBase)).distinct()
        }

        val encId = enc(id)
        for (base in candidates) {
            val json = getJson("$base/meta/$type/$encId.json", timeoutSec = 8L) ?: continue
            val detail = parseMetaDetail(json, type, id)
            if (detail != null && detail.meta.name.isNotBlank() && detail.meta.name != "Untitled") {
                return detail
            }
        }
        return null
    }

    private fun parseMetaDetail(json: JSONObject, type: String, fallbackId: String): MetaDetail? {
        val m = json.optJSONObject("meta") ?: return null

        val genres = mutableListOf<String>()
        val gArr = m.optJSONArray("genres")
        if (gArr != null) {
            for (g in 0 until gArr.length()) {
                gArr.optString(g).takeIf { it.isNotBlank() }?.let { genres.add(it) }
            }
        }

        val cast = mutableListOf<String>()
        val castArr = m.optJSONArray("cast")
        if (castArr != null) {
            for (i in 0 until castArr.length().coerceAtMost(6)) {
                castArr.optString(i).takeIf { it.isNotBlank() }?.let { cast.add(it) }
            }
        }

        val directorList = mutableListOf<String>()
        val dirArr = m.optJSONArray("director")
        if (dirArr != null) {
            for (i in 0 until dirArr.length().coerceAtMost(3)) {
                dirArr.optString(i).takeIf { it.isNotBlank() }?.let { directorList.add(it) }
            }
        } else {
            m.optString("director").takeIf { it.isNotBlank() }?.let { directorList.add(it) }
        }

        var trailerYtId: String? = null
        val trailers = m.optJSONArray("trailers")
        if (trailers != null && trailers.length() > 0) {
            for (i in 0 until trailers.length()) {
                val t = trailers.optJSONObject(i) ?: continue
                val src = t.optString("source")
                if (src.isNotBlank()) {
                    trailerYtId = src
                    if (t.optString("type").equals("Trailer", ignoreCase = true)) break
                }
            }
        }
        if (trailerYtId.isNullOrBlank()) {
            val tStreams = m.optJSONArray("trailerStreams")
            if (tStreams != null && tStreams.length() > 0) {
                trailerYtId = tStreams.optJSONObject(0)?.optString("ytId")?.takeIf { it.isNotBlank() }
            }
        }

        val resolvedImdbId = m.optString("imdb_id").takeIf { it.startsWith("tt", ignoreCase = true) }
            ?: m.optString("id").takeIf { it.startsWith("tt", ignoreCase = true) }
            ?: fallbackId.takeIf { it.startsWith("tt", ignoreCase = true) }

        val origLang = m.optString("original_language", m.optString("language", "")).trim()
        val country = m.optString("country", "").trim()

        val item = MetaItem(
            id = m.optString("id", fallbackId).ifBlank { fallbackId },
            type = m.optString("type", type),
            name = m.optString("name", "Untitled"),
            poster = m.optString("poster").takeIf { it.isNotBlank() },
            background = m.optString("background").takeIf { it.isNotBlank() },
            description = m.optString("description", ""),
            releaseInfo = m.optString("releaseInfo", m.optString("year", "")),
            imdbRating = m.optString("imdbRating", ""),
            runtime = m.optString("runtime", ""),
            genres = genres,
            trailerYtId = trailerYtId,
            cast = cast,
            director = directorList.joinToString(", "),
            imdbId = resolvedImdbId,
            originalLanguage = origLang,
            country = country
        )

        val episodes = mutableListOf<EpisodeItem>()
        val videos = m.optJSONArray("videos")
        if (videos != null) {
            for (i in 0 until videos.length()) {
                val v = videos.getJSONObject(i)
                val season = v.optInt("season", 0)
                val ep = v.optInt("episode", v.optInt("number", 0))
                if (season > 0 && ep > 0) {
                    episodes.add(
                        EpisodeItem(
                            id = v.optString("id", "$fallbackId:$season:$ep"),
                            title = v.optString("title", v.optString("name", "Episode $ep")),
                            season = season,
                            episode = ep,
                            overview = v.optString("overview", v.optString("description", "")),
                            released = v.optString("released", v.optString("firstAired", ""))
                        )
                    )
                }
            }
        }
        return MetaDetail(item, episodes.sortedWith(compareBy({ it.season }, { it.episode })))
    }

    suspend fun fetchStreams(
        context: Context,
        type: String,
        videoId: String,
        preferredImdbVideoId: String? = null,
        isAnimeTitle: Boolean = false
    ): List<StreamItem> {
        val lookupOrder = buildList {
            if (!preferredImdbVideoId.isNullOrBlank() &&
                preferredImdbVideoId.startsWith("tt", ignoreCase = true) &&
                !videoId.startsWith("tt", ignoreCase = true)
            ) {
                add(preferredImdbVideoId)
                add(videoId)
            } else {
                add(videoId)
                if (!preferredImdbVideoId.isNullOrBlank() && preferredImdbVideoId != videoId) {
                    add(preferredImdbVideoId)
                }
            }
        }

        val settings = TankStorage.getSettings(context)
        val effectiveLang = MediaClassifier.effectiveAudioLang(isAnimeTitle, settings) ?: "auto"
        val addons = TankStorage.getAddons(context)
            .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA && it.hasStreams }

        var raw: List<StreamItem> = emptyList()
        for (queryId in lookupOrder) {
            raw = fetchStreamsFromAddons(addons, type, queryId, effectiveLang, settings.skipAudioDescription)
            if (raw.isNotEmpty()) break
        }

        val lastFp = TankStorage.getLastWorkingStream(context, videoId)
            ?: preferredImdbVideoId?.let { TankStorage.getLastWorkingStream(context, it) }
        val tagged = if (lastFp != null) {
            raw.map { s ->
                if (streamFingerprint(s) == lastFp) {
                    s.copy(isLastUsed = true, compatScore = s.compatScore + 140)
                } else s
            }
        } else raw

        return if (settings.hardwareAwareSort) tagged.sortedByDescending { it.compatScore } else tagged
    }

    private suspend fun fetchStreamsFromAddons(
        addons: List<AddonConfig>,
        type: String,
        videoId: String,
        preferredLang: String,
        skipAd: Boolean
    ): List<StreamItem> = coroutineScope {
        val encodedId = enc(videoId)
        addons.map { addon ->
            async(Dispatchers.IO) {
                val json = getJson("${addon.baseUrl}/stream/$type/$encodedId.json")
                    ?: return@async emptyList()
                val streams = json.optJSONArray("streams") ?: return@async emptyList()
                buildList {
                    for (i in 0 until streams.length()) {
                        val s = streams.getJSONObject(i)
                        val directUrl = s.optString("url").takeIf { it.startsWith("http") }
                        val extUrl = s.optString("externalUrl").takeIf { it.startsWith("http") }
                        val ytId = s.optString("ytId").takeIf { it.isNotBlank() }

                        val rawLabel = listOf(
                            s.optString("name"),
                            s.optString("title"),
                            s.optString("description")
                        ).filter { it.isNotBlank() }.joinToString("\n").ifBlank { "Stream ${i + 1}" }

                        val headers = mutableMapOf<String, String>()
                        val reqHeaders = s.optJSONObject("behaviorHints")
                            ?.optJSONObject("proxyHeaders")
                            ?.optJSONObject("request")
                        reqHeaders?.keys()?.forEach { k ->
                            headers[k] = reqHeaders.optString(k)
                        }

                        add(
                            analyzeStream(
                                addonName = addon.name,
                                rawTitle = rawLabel,
                                url = directUrl,
                                externalUrl = extUrl,
                                ytId = ytId,
                                headers = headers,
                                preferredLang = preferredLang,
                                skipAd = skipAd
                            )
                        )
                    }
                }
            }
        }.awaitAll().flatten()
    }

    private fun stripSubtitleMetadata(rawLabel: String): String {
        val cleanedLines = rawLabel.lines().mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            if (trimmed.startsWith("💬") ||
                Regex("^(?:subtitles?|subs?|cc)\\s*[:\\-]", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
            ) {
                return@mapNotNull null
            }
            trimmed
                .replace(Regex("💬[^•|\\n]*"), " ")
                .replace(Regex("(?:subtitles?|subs?)\\s*[:=][^•|\\n]*", RegexOption.IGNORE_CASE), " ")
        }
        return cleanedLines.joinToString(" • ")
    }

    private fun parseSizeBytes(text: String): Pair<String, Long> {
        val m = Regex("(\\d+(?:\\.\\d+)?)\\s*(gb|gib|mb|mib)", RegexOption.IGNORE_CASE).find(text)
            ?: return "" to 0L
        val value = m.groupValues[1].toDoubleOrNull() ?: return "" to 0L
        val unit = m.groupValues[2].uppercase()
        val bytes = when {
            unit.startsWith("G") -> (value * 1024.0 * 1024.0 * 1024.0).toLong()
            unit.startsWith("M") -> (value * 1024.0 * 1024.0).toLong()
            else -> 0L
        }
        val cleanUnit = if (unit.startsWith("G")) "GB" else "MB"
        return "${m.groupValues[1]} $cleanUnit" to bytes
    }

    private fun analyzeStream(
        addonName: String,
        rawTitle: String,
        url: String?,
        externalUrl: String?,
        ytId: String?,
        headers: Map<String, String>,
        preferredLang: String,
        skipAd: Boolean
    ): StreamItem {
        val displayText = rawTitle.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" • ")
        val lower = displayText.lowercase()

        val resolution = when {
            Regex("\\b(2160p|4k|uhd)\\b").containsMatchIn(lower) -> "4K"
            Regex("\\b1080p\\b").containsMatchIn(lower) -> "1080p"
            Regex("\\b720p\\b").containsMatchIn(lower) -> "720p"
            Regex("\\b(480p|sd)\\b").containsMatchIn(lower) -> "480p"
            else -> ""
        }

        val isAv1 = Regex("\\bav1\\b").containsMatchIn(lower)
        val is10Bit = Regex("\\b(10-?bit|hi10p?|main10)\\b").containsMatchIn(lower)
        val isHdr = Regex("\\b(hdr10\\+?|hdr|dolby\\s*vision|\\bdv\\b|dovi)\\b").containsMatchIn(lower)
        val isHevc = Regex("\\b(hevc|x265|h\\.?265)\\b").containsMatchIn(lower)
        val isH264 = Regex("\\b(avc|x264|h\\.?264)\\b").containsMatchIn(lower)

        val codec = when {
            isAv1 -> "AV1"
            isHevc && is10Bit -> "HEVC 10-bit"
            isHevc -> "HEVC"
            isH264 -> "H.264"
            is10Bit -> "10-bit"
            else -> ""
        }

        val audio = when {
            Regex("\\b(truehd|atmos)\\b").containsMatchIn(lower) -> "TrueHD"
            Regex("\\b(dts-?hd|dts)\\b").containsMatchIn(lower) -> "DTS"
            Regex("\\b(eac3|ddp|dd\\+)\\b").containsMatchIn(lower) -> "DD+"
            Regex("\\b(ac3|dd5\\.1)\\b").containsMatchIn(lower) -> "AC3"
            Regex("\\b(flac|opus)\\b").containsMatchIn(lower) -> "FLAC/Opus"
            Regex("\\baac\\b").containsMatchIn(lower) -> "AAC"
            else -> ""
        }

        val (sizeText, sizeBytes) = parseSizeBytes(displayText)

        var score = 50
        var friendly = true
        val warnings = mutableListOf<String>()

        if (url == null && ytId == null) {
            score -= 100
            friendly = false
            warnings.add("Not HTTP")
        }

        when (resolution) {
            "1080p" -> score += 35
            "720p" -> score += 28
            "480p" -> score += 10
            "4K" -> {
                score -= 65
                friendly = false
                warnings.add("4K unsupported")
            }
        }

        when {
            isH264 && !is10Bit -> score += 30
            isAv1 -> {
                score -= 75
                friendly = false
                warnings.add("AV1 unsupported")
            }
            is10Bit || isHdr -> {
                score -= 60
                friendly = false
                warnings.add("10-bit/HDR may fail")
            }
            isHevc -> {
                score -= 24
                friendly = false
                warnings.add("HEVC heavy")
            }
        }

        when (audio) {
            "DD+", "AC3", "AAC" -> score += 6
            "DTS", "FLAC/Opus", "TrueHD" -> score += 4
        }

        val isCamOrTs = Regex("\\b(cam|hdcam|ts|hdts|telesync|telecine|tc|workprint|r5|scr|dvdscr)\\b")
            .containsMatchIn(lower)
        val isVettedGroup = Regex(
            "(?:[-\\.\\s\\[])(ntb|flux|ntg|cmrg|framestor|don|ctrlhd|d-z0n3|playbd|playweb|sbr|hifi|tayto|smurf|successfulcrab|peculate|monkee|kitsune|subsplease|erai-raws|mtbb|goodjobmedia)(?:[\\]\\s\\.]|$)"
        ).containsMatchIn(lower)
        val isCleanSource = Regex("\\b(web[-\\.]?dl|bluray|blu-ray|bdrip|webrip)\\b").containsMatchIn(lower)

        var trashTier = ""
        when {
            isCamOrTs -> {
                score -= 70
                friendly = false
                trashTier = "⚠ CAM/TS"
            }
            isVettedGroup -> {
                score += 18
                trashTier = "TRaSH+"
            }
            isCleanSource -> {
                score += 8
            }
        }

        val audioScope = stripSubtitleMetadata(rawTitle)
        val audioLower = audioScope.lowercase()

        val isMulti = Regex("\\b(multi|dual[-\\s]?audio|dual)\\b").containsMatchIn(audioLower)
        val hasEng = audioScope.contains("🇬🇧") || audioScope.contains("🇺🇸") ||
            Regex("\\b(eng|english)\\b").containsMatchIn(audioLower)
        val hasJpn = audioScope.contains("🇯🇵") || Regex("\\b(jpn|jap|japanese)\\b").containsMatchIn(audioLower)

        val foreignTags = buildList {
            if (audioScope.contains("🇵🇱") ||
                Regex("\\b(pol|polish|polski|lektor|dubbing\\s*pl|pl\\s*dub|dub\\s*pl|pl\\s*lektor)\\b")
                    .containsMatchIn(audioLower) ||
                Regex("[\\[(\\.\\-_ ]pl[\\])\\.\\-_ ]", RegexOption.IGNORE_CASE).containsMatchIn(audioScope)
            ) add("PL")
            if (audioScope.contains("🇷🇺") || Regex("\\b(rus|russian|mvo|dvo|avo|dub\\s*ru)\\b").containsMatchIn(audioLower)) add("RUS")
            if (audioScope.contains("🇮🇹") || Regex("\\b(ita|italian|italiano)\\b").containsMatchIn(audioLower)) add("ITA")
            if (audioScope.contains("🇫🇷") || Regex("\\b(truefrench|vff|vfq|french|vostfr)\\b").containsMatchIn(audioLower)) add("FR")
            if (audioScope.contains("🇪🇸") || audioScope.contains("🇲🇽") || Regex("\\b(castellano|latino|spanish|espanol|español)\\b").containsMatchIn(audioLower)) add("ES")
            if (audioScope.contains("🇩🇪") || Regex("\\b(german|deutsch|dl\\s*ger)\\b").containsMatchIn(audioLower)) add("DE")
            if (audioScope.contains("🇮🇳") || Regex("\\b(hindi|tamil|telugu)\\b").containsMatchIn(audioLower)) add("HI")
            if (audioScope.contains("🇧🇷") || audioScope.contains("🇵🇹") || Regex("\\b(dublado|portuguese)\\b").containsMatchIn(audioLower)) add("PT")
        }

        val isExplicitAd = Regex("\\b(audio\\s*desc\\w*|descriptive\\s*audio|dvs|visual(?:ly)?\\s*impaired|\\[ad\\])\\b")
            .containsMatchIn(audioLower)

        var langBadge = ""
        if (skipAd && isExplicitAd) {
            score -= 75
            langBadge = "⚠ AD"
        } else if (preferredLang != "auto") {
            val prefCode = preferredLang.uppercase()
            val matchesPref = when (preferredLang.lowercase()) {
                "en" -> hasEng
                "ja" -> hasJpn
                "fr" -> "FR" in foreignTags
                "es" -> "ES" in foreignTags
                "de" -> "DE" in foreignTags
                "hi" -> "HI" in foreignTags
                else -> false
            }
            val nonPrefForeign = foreignTags.filterNot {
                (preferredLang.equals("fr", true) && it == "FR") ||
                    (preferredLang.equals("es", true) && it == "ES") ||
                    (preferredLang.equals("de", true) && it == "DE") ||
                    (preferredLang.equals("hi", true) && it == "HI")
            }

            when {
                matchesPref && isMulti -> {
                    score += 30
                    langBadge = "$prefCode / MULTI"
                }
                matchesPref -> {
                    score += 28
                    langBadge = prefCode
                }
                isMulti -> {
                    score += 18
                    langBadge = "MULTI"
                }
                nonPrefForeign.isNotEmpty() -> {
                    score -= 85
                    langBadge = "⚠ ${nonPrefForeign.first()}"
                }
            }
        } else if (isMulti) {
            langBadge = "MULTI"
        }

        return StreamItem(
            addonName = addonName,
            title = displayText,
            url = url,
            externalUrl = externalUrl,
            headers = headers,
            resolution = resolution,
            codec = codec,
            audio = audio,
            sizeText = sizeText,
            sizeBytes = sizeBytes,
            tankFriendly = friendly,
            compatNote = warnings.joinToString(" • "),
            compatScore = score,
            languageBadge = langBadge,
            ytId = ytId,
            isYouTube = ytId != null && url == null,
            trashTier = trashTier
        )
    }

    suspend fun fetchExternalSubtitles(
        context: Context,
        type: String,
        videoId: String
    ): List<ExternalSubtitle> = coroutineScope {
        val encodedId = enc(videoId)
        val addons = TankStorage.getAddons(context)
            .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA && it.hasSubtitles }

        addons.map { addon ->
            async(Dispatchers.IO) {
                val json = getJson("${addon.baseUrl}/subtitles/$type/$encodedId.json")
                    ?: return@async emptyList()
                val subs = json.optJSONArray("subtitles") ?: return@async emptyList()
                buildList {
                    for (i in 0 until subs.length().coerceAtMost(20)) {
                        val s = subs.optJSONObject(i) ?: continue
                        val url = s.optString("url")
                        if (!url.startsWith("http")) continue
                        add(
                            ExternalSubtitle(
                                id = s.optString("id", "sub_$i"),
                                lang = s.optString("lang", "Unknown").uppercase(),
                                url = url,
                                addonName = addon.name
                            )
                        )
                    }
                }
            }
        }.awaitAll().flatten()
    }

    fun serializeStreams(streams: List<StreamItem>): String {
        val arr = JSONArray()
        streams.take(25).forEach { s ->
            val hObj = JSONObject()
            s.headers.forEach { (k, v) -> hObj.put(k, v) }
            arr.put(
                JSONObject()
                    .put("addon", s.addonName)
                    .put("title", s.title)
                    .put("url", s.url ?: "")
                    .put("ext", s.externalUrl ?: "")
                    .put("headers", hObj)
                    .put("res", s.resolution)
                    .put("codec", s.codec)
                    .put("audio", s.audio)
                    .put("size", s.sizeText)
                    .put("sizeBytes", s.sizeBytes)
                    .put("friendly", s.tankFriendly)
                    .put("note", s.compatNote)
                    .put("audioUrl", s.audioUrl ?: "")
                    .put("langBadge", s.languageBadge)
                    .put("ytId", s.ytId ?: "")
                    .put("isYt", s.isYouTube)
            )
        }
        return arr.toString()
    }

    fun deserializeStreams(jsonStr: String?): List<StreamItem> {
        if (jsonStr.isNullOrBlank()) return emptyList()
        val list = mutableListOf<StreamItem>()
        runCatching {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val headers = mutableMapOf<String, String>()
                val hObj = o.optJSONObject("headers")
                hObj?.keys()?.forEach { k -> headers[k] = hObj.optString(k) }
                list.add(
                    StreamItem(
                        addonName = o.optString("addon", "Addon"),
                        title = o.optString("title", "Stream"),
                        url = o.optString("url").takeIf { it.startsWith("http") },
                        externalUrl = o.optString("ext").takeIf { it.startsWith("http") },
                        headers = headers,
                        resolution = o.optString("res", ""),
                        codec = o.optString("codec", ""),
                        audio = o.optString("audio", ""),
                        sizeText = o.optString("size", ""),
                        sizeBytes = o.optLong("sizeBytes", 0L),
                        tankFriendly = o.optBoolean("friendly", true),
                        compatNote = o.optString("note", ""),
                        audioUrl = o.optString("audioUrl").takeIf { it.startsWith("http") },
                        languageBadge = o.optString("langBadge", ""),
                        ytId = o.optString("ytId").takeIf { it.isNotBlank() },
                        isYouTube = o.optBoolean("isYt", false)
                    )
                )
            }
        }
        return list
    }

    fun serializeEpisodes(episodes: List<EpisodeItem>): String {
        val arr = JSONArray()
        episodes.take(100).forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("title", e.title)
                    .put("s", e.season)
                    .put("e", e.episode)
            )
        }
        return arr.toString()
    }

    fun deserializeEpisodes(jsonStr: String?): List<EpisodeItem> {
        if (jsonStr.isNullOrBlank()) return emptyList()
        val list = mutableListOf<EpisodeItem>()
        runCatching {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    EpisodeItem(
                        id = o.getString("id"),
                        title = o.optString("title", ""),
                        season = o.optInt("s", 0),
                        episode = o.optInt("e", 0)
                    )
                )
            }
        }
        return list
    }
}
