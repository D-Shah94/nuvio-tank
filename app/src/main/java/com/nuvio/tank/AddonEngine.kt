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
    val trailerYtId: String? = null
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
    val tankFriendly: Boolean = true,
    val compatNote: String = "",
    val compatScore: Int = 50,
    val audioUrl: String? = null,
    val languageBadge: String = "",
    val ytId: String? = null,
    val isYouTube: Boolean = false
)

data class ExternalSubtitle(
    val id: String,
    val lang: String,
    val url: String,
    val addonName: String
)

object AddonEngine {

    private suspend fun getJson(url: String): JSONObject? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "NuvioTank/0.4").build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string()?.let { JSONObject(it) }
            }
        }.getOrNull()
    }

    private fun enc(value: String): String =
        URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")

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
                for (g in 0 until gArr.length()) genres.add(gArr.optString(g))
            }
            result.add(
                MetaItem(
                    id = id,
                    type = m.optString("type", fallbackType),
                    name = m.optString("name", "Untitled"),
                    poster = m.optString("poster").takeIf { it.isNotBlank() },
                    background = m.optString("background").takeIf { it.isNotBlank() },
                    description = m.optString("description", ""),
                    releaseInfo = m.optString("releaseInfo", m.optString("year", "")),
                    imdbRating = m.optString("imdbRating", ""),
                    runtime = m.optString("runtime", ""),
                    genres = genres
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
        searchQuery: String? = null
    ): List<MetaItem> {
        val url = when {
            !searchQuery.isNullOrBlank() ->
                "$baseUrl/catalog/$type/$catalogId/search=${enc(searchQuery)}.json"
            !genre.isNullOrBlank() && genre != "Popular" ->
                "$baseUrl/catalog/$type/$catalogId/genre=${enc(genre)}.json"
            else ->
                "$baseUrl/catalog/$type/$catalogId.json"
        }
        val json = getJson(url) ?: return emptyList()
        return parseMetaArray(json.optJSONArray("metas"), type)
    }

    suspend fun fetchMeta(type: String, id: String): MetaDetail? {
        val base = TankStorage.DEFAULT_CINEMETA.removeSuffix("/manifest.json")
        val json = getJson("$base/meta/$type/${enc(id)}.json") ?: return null
        val m = json.optJSONObject("meta") ?: return null

        val genres = mutableListOf<String>()
        val gArr = m.optJSONArray("genres")
        if (gArr != null) {
            for (g in 0 until gArr.length()) genres.add(gArr.optString(g))
        }

        // Extract YouTube trailer ID from Cinemeta trailers or trailerStreams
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

        val item = MetaItem(
            id = m.optString("id", id),
            type = m.optString("type", type),
            name = m.optString("name", "Untitled"),
            poster = m.optString("poster").takeIf { it.isNotBlank() },
            background = m.optString("background").takeIf { it.isNotBlank() },
            description = m.optString("description", ""),
            releaseInfo = m.optString("releaseInfo", m.optString("year", "")),
            imdbRating = m.optString("imdbRating", ""),
            runtime = m.optString("runtime", ""),
            genres = genres,
            trailerYtId = trailerYtId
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
                            id = v.optString("id", "$id:$season:$ep"),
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

    suspend fun fetchStreams(context: Context, type: String, videoId: String): List<StreamItem> =
        coroutineScope {
            val encodedId = enc(videoId)
            val settings = TankStorage.getSettings(context)
            val addons = TankStorage.getAddons(context)
                .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA && it.hasStreams }

            val raw = addons.map { addon ->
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
                            val label = listOf(
                                s.optString("name"),
                                s.optString("title"),
                                s.optString("description")
                            ).filter { it.isNotBlank() }.joinToString(" • ").ifBlank { "Stream ${i + 1}" }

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
                                    rawTitle = label,
                                    url = directUrl,
                                    externalUrl = extUrl,
                                    ytId = ytId,
                                    headers = headers,
                                    preferredLang = settings.preferredAudioLang,
                                    skipAd = settings.skipAudioDescription
                                )
                            )
                        }
                    }
                }
            }.awaitAll().flatten()

            if (settings.hardwareAwareSort) raw.sortedByDescending { it.compatScore } else raw
        }

    /**
     * Hardware-aware + language-aware + AD-aware stream scorer tuned for
     * Fire TV Stick 2nd Gen (LY73PR / MT8127D) with FFmpeg software audio enabled.
     */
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
        val text = rawTitle.replace("\n", " • ")
        val lower = text.lowercase()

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

        val sizeMatch = Regex("(\\d+(?:\\.\\d+)?\\s*(?:gb|mb))", RegexOption.IGNORE_CASE).find(text)
        val sizeText = sizeMatch?.value?.uppercase() ?: ""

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

        // With FFmpeg audio decoder bundled, DD+/AC3/AAC/DTS/TrueHD/Opus are all cleanly playable
        when (audio) {
            "DD+", "AC3", "AAC" -> score += 6
            "DTS", "FLAC/Opus", "TrueHD" -> score += 4
        }

        // Language & Audio Description analysis
        val isMulti = Regex("\\b(multi|dual[-\\s]?audio|dual)\\b").containsMatchIn(lower)
        val hasEng = text.contains("🇬🇧") || text.contains("🇺🇸") ||
            Regex("\\b(eng|english)\\b").containsMatchIn(lower)
        val hasJpn = text.contains("🇯🇵") || Regex("\\b(jpn|jap|japanese)\\b").containsMatchIn(lower)
        val foreignTags = buildList {
            if (text.contains("🇵🇱") || Regex("\\b(pl|pol|polish|lektor|dubbing\\s*pl|napisy)\\b").containsMatchIn(lower)) add("PL")
            if (text.contains("🇷🇺") || Regex("\\b(rus|russian|mvo|dvo|avo|dub\\s*ru)\\b").containsMatchIn(lower)) add("RUS")
            if (text.contains("🇮🇹") || Regex("\\b(ita|italian|italiano)\\b").containsMatchIn(lower)) add("ITA")
            if (text.contains("🇫🇷") || Regex("\\b(truefrench|vff|vfq|french|vostfr)\\b").containsMatchIn(lower)) add("FR")
            if (text.contains("🇪🇸") || text.contains("🇲🇽") || Regex("\\b(castellano|latino|spanish|espanol|español)\\b").containsMatchIn(lower)) add("ES")
            if (text.contains("🇩🇪") || Regex("\\b(german|deutsch|dl\\s*ger)\\b").containsMatchIn(lower)) add("DE")
            if (text.contains("🇮🇳") || Regex("\\b(hindi|tamil|telugu)\\b").containsMatchIn(lower)) add("HI")
            if (text.contains("🇧🇷") || text.contains("🇵🇹") || Regex("\\b(dublado|portuguese)\\b").containsMatchIn(lower)) add("PT")
        }

        val isExplicitAd = Regex("\\b(audio\\s*desc\\w*|descriptive\\s*audio|dvs|visual(?:ly)?\\s*impaired|\\[ad\\])\\b")
            .containsMatchIn(lower)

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
            title = text,
            url = url,
            externalUrl = externalUrl,
            headers = headers,
            resolution = resolution,
            codec = codec,
            audio = audio,
            sizeText = sizeText,
            tankFriendly = friendly,
            compatNote = warnings.joinToString(" • "),
            compatScore = score,
            languageBadge = langBadge,
            ytId = ytId,
            isYouTube = ytId != null && url == null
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

    // Small process-death fallback serializer (primary handoff uses PlaybackSessionStore)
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
