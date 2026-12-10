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
}
