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
    val genres: List<String> = emptyList()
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
    val compatScore: Int = 50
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
            val req = Request.Builder().url(url).header("User-Agent", "NuvioTank/0.2").build()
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
                for (g in 0 until gArr.length()) {
                    genres.add(gArr.optString(g))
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
            genres = genres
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

                            add(analyzeStream(addon.name, label, directUrl, extUrl, headers))
                        }
                    }
                }
            }.awaitAll().flatten()

            val hwSort = TankStorage.getSettings(context).hardwareAwareSort
            if (hwSort) raw.sortedByDescending { it.compatScore } else raw
        }

    /**
     * Hardware-aware stream parser & scorer tuned for Fire TV Stick 2nd Gen (MT8127D, 1080p max, H.264 HW decode).
     */
    private fun analyzeStream(
        addonName: String,
        rawTitle: String,
        url: String?,
        externalUrl: String?,
        headers: Map<String, String>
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
            Regex("\\b(truehd|dts-?hd|atmos)\\b").containsMatchIn(lower) -> "Lossless/Atmos"
            Regex("\\b(eac3|ddp|dd\\+)\\b").containsMatchIn(lower) -> "DD+"
            Regex("\\b(ac3|dd5\\.1)\\b").containsMatchIn(lower) -> "AC3"
            Regex("\\baac\\b").containsMatchIn(lower) -> "AAC"
            else -> ""
        }

        val sizeMatch = Regex("(\\d+(?:\\.\\d+)?\\s*(?:gb|mb))", RegexOption.IGNORE_CASE).find(text)
        val sizeText = sizeMatch?.value?.uppercase() ?: ""

        var score = 50
        var friendly = true
        val warnings = mutableListOf<String>()

        if (url == null) {
            score -= 100
            friendly = false
            warnings.add("Not HTTP")
        }

        when (resolution) {
            "1080p" -> score += 35
            "720p" -> score += 28
            "480p" -> score += 10
            "4K" -> {
                score -= 60
                friendly = false
                warnings.add("4K unsupported")
            }
        }

        when {
            isH264 && !is10Bit -> score += 30
            isAv1 -> {
                score -= 70
                friendly = false
                warnings.add("AV1 unsupported")
            }
            is10Bit || isHdr -> {
                score -= 55
                friendly = false
                warnings.add("10-bit/HDR may fail")
            }
            isHevc -> {
                score -= 20
                friendly = false
                warnings.add("HEVC heavy")
            }
        }

        if (audio == "Lossless/Atmos") score -= 10
        if (audio == "AAC" || audio == "AC3") score += 6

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
            compatScore = score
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
        streams.forEach { s ->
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
                    .put("friendly", s.tankFriendly)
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
                        tankFriendly = o.optBoolean("friendly", true)
                    )
                )
            }
        }
        return list
    }

    fun serializeEpisodes(episodes: List<EpisodeItem>): String {
        val arr = JSONArray()
        episodes.forEach { e ->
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
