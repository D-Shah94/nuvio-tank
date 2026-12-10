package com.nuvio.tank

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class SkipSegment(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val label: String,
    val autoSkip: Boolean
)

object IntroSkipEngine {

    private fun shortTimeoutClient() = NetworkClient.httpClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    suspend fun fetchIntroDbSegments(
        imdbId: String,
        type: String,
        season: Int,
        episode: Int,
        autoSkip: Boolean
    ): List<SkipSegment> = withContext(Dispatchers.IO) {
        val cleanId = imdbId.trim().substringBefore(":")
        if (!cleanId.startsWith("tt", ignoreCase = true)) return@withContext emptyList()

        val encId = URLEncoder.encode(cleanId, "UTF-8")
        val url = when {
            type == "movie" -> "https://api.introdb.app/segments?imdb_id=$encId&is_movie=true"
            season > 0 && episode > 0 -> "https://api.introdb.app/segments?imdb_id=$encId&season=$season&episode=$episode"
            else -> return@withContext emptyList()
        }

        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "NuvioTank/0.8")
                .build()

            shortTimeoutClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val raw = resp.body?.string().orEmpty().trim()
                if (!raw.startsWith("{")) return@use emptyList()
                val json = JSONObject(raw)

                val out = mutableListOf<SkipSegment>()
                listOf(
                    "recap" to "Skip Recap",
                    "intro" to "Skip Intro",
                    "outro" to "Skip Outro"
                ).forEach { (key, label) ->
                    val segObj = json.optJSONObject(key) ?: return@forEach
                    val startMs = extractMs(segObj, "start_ms", "start_sec")
                    val endMs = extractMs(segObj, "end_ms", "end_sec")
                    if (startMs >= 0L && endMs > startMs + 2_000L) {
                        out.add(
                            SkipSegment(
                                id = "introdb_${cleanId}_${season}_${episode}_$key",
                                startMs = startMs,
                                endMs = endMs,
                                label = label,
                                autoSkip = autoSkip && key != "outro"
                            )
                        )
                    }
                }
                out.sortedBy { it.startMs }
            }
        }.getOrDefault(emptyList()).ifEmpty {
            if (MediaClassifier.isSeriesLike(type) && season == 1 && episode > 0) {
                fetchAniSkipSegments(cleanId, episode, autoSkip)
            } else {
                emptyList()
            }
        }
    }

    private fun fetchAniSkipSegments(imdbId: String, episode: Int, autoSkip: Boolean): List<SkipSegment> {
        return runCatching {
            val client = shortTimeoutClient()
            val encId = URLEncoder.encode(imdbId, "UTF-8")
            val mapReq = Request.Builder()
                .url("https://arm.haglund.dev/api/v2/imdb?id=$encId")
                .header("User-Agent", "NuvioTank/0.8")
                .build()
            val malId = client.newCall(mapReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use -1
                val raw = resp.body?.string().orEmpty().trim()
                if (!raw.startsWith("[")) return@use -1
                val arr = JSONArray(raw)
                var found = -1
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i)?.optInt("myanimelist", -1) ?: -1
                    if (m > 0) {
                        found = m
                        break
                    }
                }
                found
            }
            if (malId <= 0) return@runCatching emptyList()

            val skipReq = Request.Builder()
                .url("https://api.aniskip.com/v2/skip-times/$malId/$episode?types=op&types=ed&episodeLength=0")
                .header("User-Agent", "NuvioTank/0.8")
                .build()
            client.newCall(skipReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val raw = resp.body?.string().orEmpty().trim()
                if (!raw.startsWith("{")) return@use emptyList()
                val root = JSONObject(raw)
                if (!root.optBoolean("found", false)) return@use emptyList()
                val results = root.optJSONArray("results") ?: return@use emptyList()
                val out = mutableListOf<SkipSegment>()
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val interval = item.optJSONObject("interval") ?: continue
                    val startMs = (interval.optDouble("startTime", -1.0) * 1000.0).toLong()
                    val endMs = (interval.optDouble("endTime", -1.0) * 1000.0).toLong()
                    if (startMs < 0L || endMs <= startMs + 2_000L) continue
                    val skipType = item.optString("skipType", "op").lowercase()
                    val label = if (skipType == "ed") "Skip Ending" else "Skip Opening"
                    val id = item.optString("skipId", "aniskip_${malId}_${episode}_$i")
                    out.add(SkipSegment(id, startMs, endMs, label, autoSkip && skipType == "op"))
                }
                out.sortedBy { it.startMs }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun fetchSponsorBlockSegments(youtubeVideoId: String): List<SkipSegment> =
        withContext(Dispatchers.IO) {
            val vid = youtubeVideoId.trim()
            if (vid.isBlank()) return@withContext emptyList()

            val encId = URLEncoder.encode(vid, "UTF-8")
            val cats = URLEncoder.encode("""["sponsor","selfpromo","interaction"]""", "UTF-8")
            val url = "https://sponsor.ajay.app/api/skipSegments?videoID=$encId&categories=$cats"

            runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "NuvioTank/0.8")
                    .build()

                shortTimeoutClient().newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val raw = resp.body?.string().orEmpty().trim()
                    if (!raw.startsWith("[")) return@use emptyList()
                    val arr = JSONArray(raw)
                    val out = mutableListOf<SkipSegment>()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val seg = item.optJSONArray("segment") ?: continue
                        if (seg.length() < 2) continue
                        val startMs = (seg.optDouble(0, -1.0) * 1000.0).toLong()
                        val endMs = (seg.optDouble(1, -1.0) * 1000.0).toLong()
                        if (startMs < 0L || endMs <= startMs + 1_500L) continue
                        val cat = item.optString("category", "sponsor")
                        val label = when (cat) {
                            "selfpromo" -> "Self-Promo"
                            "interaction" -> "Reminder"
                            else -> "Sponsor"
                        }
                        val uuid = item.optString("UUID", "sb_${vid}_$i")
                        out.add(
                            SkipSegment(
                                id = uuid,
                                startMs = startMs,
                                endMs = endMs,
                                label = label,
                                autoSkip = true
                            )
                        )
                    }
                    out.sortedBy { it.startMs }
                }
            }.getOrDefault(emptyList())
        }

    suspend fun fetchDeArrowTitle(youtubeVideoId: String): String? = withContext(Dispatchers.IO) {
        val vid = youtubeVideoId.trim()
        if (vid.isBlank()) return@withContext null
        runCatching {
            val encId = URLEncoder.encode(vid, "UTF-8")
            val req = Request.Builder()
                .url("https://sponsor.ajay.app/api/branding?videoID=$encId")
                .header("User-Agent", "NuvioTank/0.8")
                .build()
            shortTimeoutClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty().trim()
                if (!raw.startsWith("{")) return@use null
                val titles = JSONObject(raw).optJSONArray("titles") ?: return@use null
                for (i in 0 until titles.length()) {
                    val t = titles.optJSONObject(i) ?: continue
                    if (t.optBoolean("original", false)) continue
                    val votes = t.optInt("votes", 0)
                    val locked = t.optBoolean("locked", false)
                    val text = t.optString("title").trim()
                    if (text.isNotBlank() && (locked || votes >= 0)) {
                        return@use text.replace(Regex("^>\\s*"), "")
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun extractMs(obj: JSONObject, msKey: String, secKey: String): Long {
        if (obj.has(msKey) && !obj.isNull(msKey)) {
            val v = obj.optLong(msKey, -1L)
            if (v >= 0L) return v
        }
        if (obj.has(secKey) && !obj.isNull(secKey)) {
            val sec = obj.optDouble(secKey, -1.0)
            if (sec >= 0.0) return (sec * 1000.0).toLong()
        }
        return -1L
    }
}
