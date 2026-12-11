package com.nuvio.tank

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

data class YouTubeDeviceAuthStart(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val verificationUrlComplete: String = verificationUrl,
    val intervalSec: Int = 5,
    val expiresInSec: Int = 1800,
    val error: String? = null
)

sealed class YouTubePollResult {
    object Pending : YouTubePollResult()
    data class SlowDown(val nextIntervalSec: Int) : YouTubePollResult()
    data class Approved(val session: YouTubeAuthSession) : YouTubePollResult()
    data class Failed(val reason: String) : YouTubePollResult()
}

object YouTubeAuthEngine {
    private const val DEVICE_CODE_URL = "https://oauth2.googleapis.com/device/code"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val BROWSE_URL = "https://www.youtube.com/youtubei/v1/browse"
    private const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player"
    private const val YT_SCOPE = "https://www.googleapis.com/auth/youtube"
    private const val TV_CLIENT_VERSION = "7.20250601.16.00"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    suspend fun startDeviceLogin(context: Context): YouTubeDeviceAuthStart = withContext(Dispatchers.IO) {
        startDeviceLoginSync(context)
    }

    fun startDeviceLoginSync(context: Context): YouTubeDeviceAuthStart {
        val creds = TankStorage.getYouTubeOAuthCreds(context)
            ?: return YouTubeDeviceAuthStart(
                deviceCode = "",
                userCode = "",
                verificationUrl = "",
                error = "Add your Google TV OAuth Client ID & Secret on the Local Phone Dashboard (Settings → Accounts, QR & Addons) first."
            )

        val body = FormBody.Builder()
            .add("client_id", creds.clientId)
            .add("scope", YT_SCOPE)
            .build()

        val req = Request.Builder()
            .url(DEVICE_CODE_URL)
            .post(body)
            .build()

        return runCatching {
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(raw) }.getOrNull()
                if (!resp.isSuccessful || json == null) {
                    val err = json?.optString("error_description", json.optString("error", "HTTP ${resp.code}"))
                        ?: "HTTP ${resp.code}"
                    return@use YouTubeDeviceAuthStart("", "", "", error = "Google OAuth error: $err")
                }
                val userCode = json.getString("user_code")
                val baseUrl = json.optString("verification_url", "https://www.google.com/device")
                val completeUrl = json.optString("verification_url_complete", "").takeIf { it.startsWith("http", true) }
                    ?: run {
                        val sep = if (baseUrl.contains("?")) "&" else "?"
                        "$baseUrl${sep}user_code=${URLEncoder.encode(userCode, "UTF-8")}"
                    }
                YouTubeDeviceAuthStart(
                    deviceCode = json.getString("device_code"),
                    userCode = userCode,
                    verificationUrl = baseUrl,
                    verificationUrlComplete = completeUrl,
                    intervalSec = json.optInt("interval", 5).coerceAtLeast(3),
                    expiresInSec = json.optInt("expires_in", 1800)
                )
            }
        }.getOrElse { e ->
            YouTubeDeviceAuthStart("", "", "", error = "Network error: ${e.message}")
        }
    }

    suspend fun pollDeviceLogin(
        context: Context,
        deviceCode: String,
        currentIntervalSec: Int
    ): YouTubePollResult = withContext(Dispatchers.IO) {
        pollDeviceLoginSync(context, deviceCode, currentIntervalSec)
    }

    fun pollDeviceLoginSync(
        context: Context,
        deviceCode: String,
        currentIntervalSec: Int
    ): YouTubePollResult {
        val creds = TankStorage.getYouTubeOAuthCreds(context)
            ?: return YouTubePollResult.Failed("Missing Google TV OAuth credentials")

        val body = FormBody.Builder()
            .add("client_id", creds.clientId)
            .add("client_secret", creds.clientSecret)
            .add("device_code", deviceCode)
            .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
            .build()

        val req = Request.Builder().url(TOKEN_URL).post(body).build()

        return runCatching {
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(raw) }.getOrNull()
                    ?: return@use YouTubePollResult.Failed("Invalid token response (HTTP ${resp.code})")

                if (resp.isSuccessful && json.has("access_token")) {
                    val access = json.getString("access_token")
                    val refresh = json.optString("refresh_token", "")
                    val expiresIn = json.optLong("expires_in", 3500L)
                    val session = YouTubeAuthSession(
                        accessToken = access,
                        refreshToken = refresh,
                        expiresAtMs = System.currentTimeMillis() + (expiresIn * 1000L) - 60_000L,
                        accountLabel = "YouTube Connected"
                    )
                    TankStorage.saveYouTubeAuthSession(context, session)
                    return@use YouTubePollResult.Approved(session)
                }

                when (json.optString("error")) {
                    "authorization_pending" -> YouTubePollResult.Pending
                    "slow_down" -> YouTubePollResult.SlowDown(currentIntervalSec + 5)
                    "access_denied" -> YouTubePollResult.Failed("Sign-in cancelled on phone")
                    "expired_token" -> YouTubePollResult.Failed("Code expired — try again")
                    else -> YouTubePollResult.Failed(
                        json.optString("error_description", json.optString("error", "HTTP ${resp.code}"))
                    )
                }
            }
        }.getOrElse { e ->
            YouTubePollResult.Failed("Network error: ${e.message}")
        }
    }

    private fun getValidAccessTokenSync(context: Context): String? {
        val session = TankStorage.getYouTubeAuthSession(context) ?: return null
        val now = System.currentTimeMillis()
        if (session.accessToken.isNotBlank() && session.expiresAtMs > now + 30_000L) {
            return session.accessToken
        }
        if (session.refreshToken.isBlank()) return session.accessToken.takeIf { it.isNotBlank() }
        val creds = TankStorage.getYouTubeOAuthCreds(context) ?: return null

        val body = FormBody.Builder()
            .add("client_id", creds.clientId)
            .add("client_secret", creds.clientSecret)
            .add("refresh_token", session.refreshToken)
            .add("grant_type", "refresh_token")
            .build()

        val req = Request.Builder().url(TOKEN_URL).post(body).build()
        return runCatching {
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string().orEmpty())
                val newAccess = json.optString("access_token")
                if (newAccess.isBlank()) return@use null
                val expiresIn = json.optLong("expires_in", 3500L)
                val updated = session.copy(
                    accessToken = newAccess,
                    expiresAtMs = System.currentTimeMillis() + (expiresIn * 1000L) - 60_000L
                )
                TankStorage.saveYouTubeAuthSession(context, updated)
                newAccess
            }
        }.getOrNull()
    }

    /**
     * Fetches authenticated YouTube TV feeds via InnerTube TVHTML5 browse API:
     * - "FEwhat_to_watch" (Home)
     * - "FEsubscriptions" (Subscriptions)
     * - "VLWL" (Watch Later)
     * - "FEhistory" (Synced Watch History)
     */
    suspend fun fetchBrowseFeed(
        context: Context,
        browseId: String
    ): Pair<List<YouTubeVideoItem>, String?> = withContext(Dispatchers.IO) {
        val token = getValidAccessTokenSync(context)
            ?: return@withContext emptyList<YouTubeVideoItem>() to "Not signed into YouTube — tap Sign In to link your account."

        val payload = JSONObject()
            .put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "TVHTML5")
                        .put("clientVersion", TV_CLIENT_VERSION)
                        .put("hl", "en")
                        .put("gl", "GB")
                )
            )
            .put("browseId", browseId)
            .toString()
            .toRequestBody(JSON_MEDIA)

        val req = Request.Builder()
            .url(BROWSE_URL)
            .header("Authorization", "Bearer $token")
            .header("X-YouTube-Client-Name", "7")
            .header("X-YouTube-Client-Version", TV_CLIENT_VERSION)
            .header("Content-Type", "application/json")
            .header("Origin", "https://www.youtube.com")
            .header(
                "User-Agent",
                "Mozilla/5.0 (SMART-TV; Linux; Tizen 5.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/85.0.4183.93 TV Safari/537.36"
            )
            .post(payload)
            .build()

        runCatching {
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) {
                    return@use emptyList<YouTubeVideoItem>() to "YouTube token expired — sign in again."
                }
                if (!resp.isSuccessful) {
                    return@use emptyList<YouTubeVideoItem>() to "YouTube API returned HTTP ${resp.code}"
                }
                val root = JSONObject(raw)
                val collected = LinkedHashMap<String, YouTubeVideoItem>()
                collectVideoItems(root, collected, maxItems = 48)
                collected.values.toList() to null
            }
        }.getOrElse { e ->
            emptyList<YouTubeVideoItem>() to "YouTube feed error: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun collectVideoItems(
        node: Any?,
        out: LinkedHashMap<String, YouTubeVideoItem>,
        maxItems: Int
    ) {
        if (node == null || out.size >= maxItems) return
        when (node) {
            is JSONObject -> {
                // TVHTML5 returns tileRenderer; fallback renderers cover playlist/history responses
                node.optJSONObject("tileRenderer")?.let { tile ->
                    parseTileRenderer(tile)?.let { item ->
                        if (!out.containsKey(item.videoId)) out[item.videoId] = item
                    }
                    return
                }
                val directVid = node.optString("videoId")
                if (directVid.length == 11 && (node.has("title") || node.has("headline"))) {
                    parseStandardVideoRenderer(node, directVid)?.let { item ->
                        if (!out.containsKey(item.videoId)) out[item.videoId] = item
                    }
                    return
                }
                val keys = node.keys()
                while (keys.hasNext() && out.size < maxItems) {
                    val k = keys.next()
                    if (k == "responseContext" || k == "trackingParams") continue
                    collectVideoItems(node.opt(k), out, maxItems)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    if (out.size >= maxItems) break
                    collectVideoItems(node.opt(i), out, maxItems)
                }
            }
        }
    }

    private fun parseTileRenderer(tile: JSONObject): YouTubeVideoItem? {
        val vid = tile.optJSONObject("onSelectCommand")
            ?.optJSONObject("watchEndpoint")
            ?.optString("videoId")
            ?.takeIf { it.length == 11 }
            ?: tile.optString("contentId").takeIf { it.length == 11 }
            ?: return null

        val meta = tile.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer")
        val title = extractText(meta?.optJSONObject("title")).ifBlank { "Untitled Video" }

        val lines = mutableListOf<String>()
        val lineArr = meta?.optJSONArray("lines")
        if (lineArr != null) {
            for (i in 0 until lineArr.length()) {
                val items = lineArr.optJSONObject(i)
                    ?.optJSONObject("lineRenderer")
                    ?.optJSONArray("items") ?: continue
                val parts = mutableListOf<String>()
                for (j in 0 until items.length()) {
                    val txt = extractText(items.optJSONObject(j)?.optJSONObject("lineItemRenderer")?.optJSONObject("text"))
                    if (txt.isNotBlank()) parts.add(txt)
                }
                if (parts.isNotEmpty()) lines.add(parts.joinToString(" • "))
            }
        }

        val header = tile.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")
        val thumb = extractBestThumb(header?.optJSONObject("thumbnail"))
            ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"

        var durationSec = 0L
        var isLive = false
        val overlays = header?.optJSONArray("thumbnailOverlays")
        if (overlays != null) {
            for (i in 0 until overlays.length()) {
                val ts = overlays.optJSONObject(i)?.optJSONObject("thumbnailOverlayTimeStatusRenderer") ?: continue
                val style = ts.optString("style", "")
                val text = extractText(ts.optJSONObject("text"))
                if (style.equals("LIVE", true) || text.equals("LIVE", true)) {
                    isLive = true
                } else {
                    durationSec = parseClockDurationSec(text)
                }
            }
        }

        val channel = lines.firstOrNull().orEmpty()
        val metaLine = lines.drop(1).joinToString(" • ")

        return YouTubeVideoItem(
            videoId = vid,
            url = "https://www.youtube.com/watch?v=$vid",
            title = title,
            channelName = channel,
            thumbnailUrl = thumb,
            durationSec = durationSec,
            metaLine = metaLine,
            isLive = isLive
        )
    }

    private fun parseStandardVideoRenderer(obj: JSONObject, vid: String): YouTubeVideoItem? {
        val title = extractText(obj.optJSONObject("title"))
            .ifBlank { extractText(obj.optJSONObject("headline")) }
        if (title.isBlank()) return null

        val channel = extractText(obj.optJSONObject("shortBylineText"))
            .ifBlank { extractText(obj.optJSONObject("longBylineText")) }
            .ifBlank { extractText(obj.optJSONObject("ownerText")) }
        val views = extractText(obj.optJSONObject("shortViewCountText"))
        val published = extractText(obj.optJSONObject("publishedTimeText"))
        val lenText = extractText(obj.optJSONObject("lengthText"))
        val isLive = lenText.equals("LIVE", true)
        val durSec = if (isLive) 0L else parseClockDurationSec(lenText)
        val thumb = extractBestThumb(obj.optJSONObject("thumbnail"))
            ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"

        return YouTubeVideoItem(
            videoId = vid,
            url = "https://www.youtube.com/watch?v=$vid",
            title = title,
            channelName = channel,
            thumbnailUrl = thumb,
            durationSec = durSec,
            metaLine = listOf(views, published).filter { it.isNotBlank() }.joinToString(" • "),
            isLive = isLive
        )
    }

    private fun extractText(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple.trim()
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().trim()
    }

    private fun extractBestThumb(thumbObj: JSONObject?): String? {
        val arr = thumbObj?.optJSONArray("thumbnails") ?: return null
        var bestUrl: String? = null
        var bestW = -1
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val u = t.optString("url")
            val w = t.optInt("width", 0)
            if (u.startsWith("http") && w >= bestW) {
                bestW = w
                bestUrl = u
            }
        }
        return bestUrl
    }

    private fun parseClockDurationSec(text: String): Long {
        val parts = text.trim().split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60L + parts[1]
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            else -> 0L
        }
    }

    private data class AuthClientSpec(
        val name: String,
        val version: String,
        val headerId: String,
        val ua: String,
        val extraClientFields: Map<String, Any> = emptyMap()
    )

    private data class AuthFmt(
        val url: String,
        val mime: String,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
        val lang: String,
        val isAd: Boolean
    )

    /**
     * Resolves playback streams using the signed-in Google OAuth Bearer token via InnerTube
     * `/youtubei/v1/player` (TVHTML5 -> ANDROID_VR fallback) with `racyCheckOk` & `contentCheckOk`
     * so age-restricted videos play natively inside Nuvio Tank without LOGIN_REQUIRED errors.
     */
    fun resolveAuthenticatedPlaybackSync(
        context: Context,
        videoId: String,
        deArrowTitle: String? = null
    ): YouTubeResolvedPlayback? {
        val token = getValidAccessTokenSync(context) ?: return null
        val settings = TankStorage.getSettings(context)
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"

        val clients = listOf(
            AuthClientSpec(
                name = "TVHTML5",
                version = TV_CLIENT_VERSION,
                headerId = "7",
                ua = "Mozilla/5.0 (SMART-TV; Linux; Tizen 5.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/85.0.4183.93 TV Safari/537.36"
            ),
            AuthClientSpec(
                name = "ANDROID_VR",
                version = "1.60.19",
                headerId = "28",
                ua = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                extraClientFields = mapOf(
                    "deviceMake" to "Oculus",
                    "deviceModel" to "Quest 3",
                    "osName" to "Android",
                    "osVersion" to "12L",
                    "androidSdkVersion" to 32
                )
            )
        )

        var lastErr: String? = null
        for (client in clients) {
            val clientObj = JSONObject()
                .put("clientName", client.name)
                .put("clientVersion", client.version)
                .put("hl", "en")
                .put("gl", "GB")
            client.extraClientFields.forEach { (k, v) -> clientObj.put(k, v) }

            val payload = JSONObject()
                .put("context", JSONObject().put("client", clientObj))
                .put("videoId", videoId)
                .put("racyCheckOk", true)
                .put("contentCheckOk", true)
                .toString()
                .toRequestBody(JSON_MEDIA)

            val req = Request.Builder()
                .url(PLAYER_URL)
                .header("Authorization", "Bearer $token")
                .header("X-YouTube-Client-Name", client.headerId)
                .header("X-YouTube-Client-Version", client.version)
                .header("Content-Type", "application/json")
                .header("Origin", "https://www.youtube.com")
                .header("User-Agent", client.ua)
                .post(payload)
                .build()

            val parsed = runCatching {
                NetworkClient.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastErr = "YouTube auth player HTTP ${resp.code}"
                        return@use null
                    }
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val playability = root.optJSONObject("playabilityStatus")
                    val status = playability?.optString("status", "").orEmpty()
                    if (!status.equals("OK", true)) {
                        lastErr = playability?.optString("reason", status).orEmpty().ifBlank { status }
                        return@use null
                    }

                    val details = root.optJSONObject("videoDetails")
                    val title = deArrowTitle?.takeIf { it.isNotBlank() }
                        ?: details?.optString("title", "").orEmpty().ifBlank { "YouTube Video" }
                    val channelName = details?.optString("author", "").orEmpty()
                    val durationSec = details?.optString("lengthSeconds", "0")?.toLongOrNull() ?: 0L
                    val isLive = details?.optBoolean("isLiveContent", false) == true && durationSec == 0L
                    val thumb = extractBestThumb(details?.optJSONObject("thumbnail"))
                        ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

                    val streamingData = root.optJSONObject("streamingData") ?: return@use null
                    val hlsUrl = streamingData.optString("hlsManifestUrl", "").takeIf { it.startsWith("http") }
                    val resultStreams = mutableListOf<StreamItem>()
                    val hdrs = mapOf("User-Agent" to client.ua)

                    if (isLive && hlsUrl != null) {
                        resultStreams.add(
                            StreamItem(
                                addonName = "YouTube",
                                title = "LIVE HLS • $title",
                                url = hlsUrl,
                                externalUrl = watchUrl,
                                headers = hdrs,
                                resolution = "LIVE",
                                codec = "HLS",
                                tankFriendly = true,
                                isYouTube = true,
                                ytId = videoId
                            )
                        )
                    }

                    // Parse adaptiveFormats (direct URLs only)
                    val adaptiveArr = streamingData.optJSONArray("adaptiveFormats")
                    val videoFmts = mutableListOf<AuthFmt>()
                    val audioFmts = mutableListOf<AuthFmt>()
                    if (adaptiveArr != null) {
                        for (i in 0 until adaptiveArr.length()) {
                            val f = adaptiveArr.optJSONObject(i) ?: continue
                            val u = f.optString("url", "").takeIf { it.startsWith("http") } ?: continue
                            val mime = f.optString("mimeType", "")
                            val height = f.optInt("height", 0)
                            val fps = f.optInt("fps", 30)
                            val bitrate = f.optInt("averageBitrate", f.optInt("bitrate", 0))
                            val trackObj = f.optJSONObject("audioTrack")
                            val trackName = trackObj?.optString("displayName", "").orEmpty().lowercase()
                            val trackId = trackObj?.optString("id", "").orEmpty().lowercase()
                            val lang = trackId.substringBefore(".").substringBefore("-").substringBefore("_")
                            val isAd = trackName.contains("descriptive") || trackName.contains("audio description")
                            val fmt = AuthFmt(u, mime, height, fps, bitrate, lang, isAd)
                            when {
                                mime.startsWith("video/", true) && height in 360..1080 &&
                                    (mime.contains("avc", true) || mime.contains("mp4", true)) -> videoFmts.add(fmt)
                                mime.startsWith("audio/", true) -> audioFmts.add(fmt)
                            }
                        }
                    }

                    val prefLang = settings.preferredAudioLang.lowercase()
                    val bestAudio = audioFmts.maxByOrNull { a ->
                        var sc = a.bitrate / 16000
                        if (settings.skipAudioDescription && a.isAd) sc -= 500
                        if (prefLang != "auto" && a.lang == prefLang) sc += 80
                        if (a.mime.contains("mp4a", true) || a.mime.contains("audio/mp4", true)) sc += 30
                        sc
                    }

                    if (bestAudio != null && videoFmts.isNotEmpty()) {
                        videoFmts
                            .sortedWith(
                                compareByDescending<AuthFmt> { it.mime.contains("avc", true) }
                                    .thenBy { v ->
                                        when {
                                            v.height >= 1000 && v.fps <= 30 -> 0
                                            v.height in 700..999 && v.fps <= 30 -> 1
                                            v.height in 700..999 -> 2
                                            v.height >= 1000 -> 3
                                            else -> 4
                                        }
                                    }.thenByDescending { it.height }
                            )
                            .distinctBy { "${it.height}_${if (it.fps > 30) 60 else 30}" }
                            .forEach { v ->
                                val res = "${v.height}p"
                                val fpsTag = if (v.fps > 30) "${v.fps}fps" else ""
                                resultStreams.add(
                                    StreamItem(
                                        addonName = "YouTube",
                                        title = "$res $fpsTag H.264 + AAC • $title".replace("  ", " ").trim(),
                                        url = v.url,
                                        externalUrl = watchUrl,
                                        headers = hdrs,
                                        resolution = res,
                                        codec = "H.264",
                                        audio = "AAC",
                                        tankFriendly = true,
                                        audioUrl = bestAudio.url,
                                        isYouTube = true,
                                        ytId = videoId
                                    )
                                )
                            }
                    }

                    // Muxed progressive MP4 fallback
                    val muxedArr = streamingData.optJSONArray("formats")
                    if (muxedArr != null) {
                        val muxed = mutableListOf<Pair<Int, String>>()
                        for (i in 0 until muxedArr.length()) {
                            val f = muxedArr.optJSONObject(i) ?: continue
                            val u = f.optString("url", "").takeIf { it.startsWith("http") } ?: continue
                            val h = f.optInt("height", 0)
                            if (h in 240..1080) muxed.add(h to u)
                        }
                        muxed.sortedByDescending { it.first }.forEach { (h, u) ->
                            resultStreams.add(
                                StreamItem(
                                    addonName = "YouTube",
                                    title = "${h}p Muxed MP4 • $title",
                                    url = u,
                                    externalUrl = watchUrl,
                                    headers = hdrs,
                                    resolution = "${h}p",
                                    codec = "H.264",
                                    audio = "AAC",
                                    tankFriendly = true,
                                    isYouTube = true,
                                    ytId = videoId
                                )
                            )
                        }
                    }

                    if (resultStreams.isEmpty() && hlsUrl != null) {
                        resultStreams.add(
                            StreamItem(
                                addonName = "YouTube",
                                title = "HLS Stream • $title",
                                url = hlsUrl,
                                externalUrl = watchUrl,
                                headers = hdrs,
                                resolution = "AUTO",
                                codec = "HLS",
                                tankFriendly = true,
                                isYouTube = true,
                                ytId = videoId
                            )
                        )
                    }

                    if (resultStreams.isEmpty()) return@use null

                    // Captions normalized to fmt=vtt
                    val subs = mutableListOf<ExternalSubtitle>()
                    val capTracks = root.optJSONObject("captions")
                        ?.optJSONObject("playerCaptionsTracklistRenderer")
                        ?.optJSONArray("captionTracks")
                    if (capTracks != null) {
                        for (i in 0 until capTracks.length().coerceAtMost(14)) {
                            val ct = capTracks.optJSONObject(i) ?: continue
                            val baseCapUrl = ct.optString("baseUrl", "").takeIf { it.startsWith("http") } ?: continue
                            val langCode = ct.optString("languageCode", "EN").uppercase()
                            val isAuto = ct.optString("kind", "").equals("asr", true)
                            val vttUrl = if (baseCapUrl.contains("fmt=vtt", true)) baseCapUrl
                            else if (Regex("([?&])fmt=[^&]+", RegexOption.IGNORE_CASE).containsMatchIn(baseCapUrl))
                                baseCapUrl.replace(Regex("([?&])fmt=[^&]+", RegexOption.IGNORE_CASE), "$1fmt=vtt")
                            else "${baseCapUrl}${if (baseCapUrl.contains("?")) "&" else "?"}fmt=vtt"
                            subs.add(
                                ExternalSubtitle(
                                    id = "yt_auth_sub_$i",
                                    lang = langCode,
                                    url = vttUrl,
                                    addonName = if (isAuto) "YouTube (Auto)" else "YouTube"
                                )
                            )
                        }
                    }

                    YouTubeResolvedPlayback(
                        title = title,
                        videoId = videoId,
                        channelName = channelName,
                        thumbnailUrl = thumb,
                        durationSec = durationSec,
                        streams = resultStreams,
                        subtitles = subs,
                        relatedVideos = emptyList(),
                        isLive = isLive,
                        error = null
                    )
                }
            }.getOrNull()

            if (parsed != null && parsed.streams.isNotEmpty()) return parsed
        }

        return lastErr?.let {
            YouTubeResolvedPlayback(
                title = deArrowTitle ?: "YouTube Video",
                videoId = videoId,
                streams = emptyList(),
                subtitles = emptyList(),
                isLive = false,
                error = it
            )
        }
    }
}
