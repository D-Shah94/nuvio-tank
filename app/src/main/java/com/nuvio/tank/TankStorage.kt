package com.nuvio.tank

import android.content.Context
import android.util.Base64
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class AddonCatalogDef(
    val type: String,
    val id: String,
    val name: String
)

data class AddonConfig(
    val manifestUrl: String,
    val name: String,
    val description: String = "",
    val hasStreams: Boolean = true,
    val hasSubtitles: Boolean = false,
    val hasMeta: Boolean = false,
    val catalogs: List<AddonCatalogDef> = emptyList()
) {
    val baseUrl: String
        get() = manifestUrl.trim().removeSuffix("/").removeSuffix("/manifest.json")
}

data class XtreamConfig(
    val serverUrl: String,
    val username: String,
    val password: String
) {
    val isValid: Boolean
        get() = (serverUrl.trim().startsWith("http://", true) || serverUrl.trim().startsWith("https://", true)) &&
            username.isNotBlank() && password.isNotBlank()

    val normalizedBase: String
        get() = serverUrl.trim().removeSuffix("/")
}

data class WatchProgress(
    val contentId: String,
    val type: String,
    val name: String,
    val poster: String?,
    val videoId: String,
    val season: Int = 0,
    val episode: Int = 0,
    val episodeTitle: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis()
) {
    val progressPercent: Int
        get() = if (durationMs > 0) ((positionMs * 100) / durationMs).toInt().coerceIn(0, 100) else 0

    val isCompleted: Boolean
        get() = durationMs > 0 && progressPercent >= 90

    val progressKey: String
        get() = if (type == "series" && season > 0 && episode > 0) {
            "${contentId}_s${season}e${episode}"
        } else {
            contentId
        }
}

data class LibraryEntry(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val releaseInfo: String = ""
)

data class NuvioProfile(
    val profileIndex: Int,
    val name: String,
    val usesPrimaryAddons: Boolean = false
)

data class NuvioAccountSession(
    val email: String,
    val accessToken: String,
    val refreshToken: String,
    val activeProfileIndex: Int = 1,
    val profiles: List<NuvioProfile> = listOf(NuvioProfile(1, "Main", false))
)

data class YouTubeOAuthCreds(
    val clientId: String,
    val clientSecret: String
) {
    val isValid: Boolean
        get() = clientId.trim().isNotBlank() && clientSecret.trim().isNotBlank()
}

data class YouTubeAuthSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMs: Long,
    val accountLabel: String = "Signed In"
)

data class TankSettings(
    val useExternalPlayer: Boolean = false,
    val hardwareAwareSort: Boolean = true,
    val autoFailover: Boolean = true,
    val subtitleSizeSp: Float = 20f,
    val subtitleYellow: Boolean = false,
    val subtitleEdgeStyle: Int = 0,
    val subtitleBold: Boolean = true,
    val subtitleBottomMarginLevel: Int = 1,
    val nightMode: Boolean = false,
    val aspectMode: Int = 0,
    val appVolumePercent: Int = 100,
    val preferredAudioLang: String = "en",
    val skipAudioDescription: Boolean = true,
    val preferredSubLang: String = "en",
    val preferFfmpegAudio: Boolean = true,
    val enableSkipIntro: Boolean = true,
    val autoSkipIntro: Boolean = false,
    val enableSponsorBlock: Boolean = true,
    val enableDeArrow: Boolean = true,
    val cloudPushEnabled: Boolean = true,
    val dohProvider: String = "system",
    val customSubtitleFont: String = "",
    val accentColor: String = "cyan",
    val showHeroOnHome: Boolean = true,
    val showContinueWatchingOnHome: Boolean = true,
    val showPopularMoviesOnHome: Boolean = true,
    val showPopularSeriesOnHome: Boolean = true,
    val showAddonCatalogsOnHome: Boolean = true,
    val showLiveTvTab: Boolean = true,
    val showStreamInfoOnStart: Boolean = true
)

object TankStorage {
    private const val PREFS = "nuvio_tank_v2"
    private const val LEGACY_PREFS = "nuvio_tank_prefs"
    private const val KEY_ADDONS = "addons_v2"
    private const val KEY_HISTORY = "watch_history"
    private const val KEY_LIBRARY = "library_items"
    private const val KEY_M3U_URL = "iptv_m3u_url"
    private const val KEY_EPG_URL = "iptv_epg_url"
    private const val KEY_XTREAM = "iptv_xtream_json"
    private const val KEY_LIVE_FAVS = "iptv_favorite_keys"
    private const val KEY_LIVE_RECENTS = "iptv_recent_keys"
    private const val KEY_YT_HISTORY = "youtube_history_json"
    private const val KEY_YT_OAUTH_CREDS = "youtube_oauth_creds_json"
    private const val KEY_YT_AUTH_SESSION = "youtube_auth_session_json"
    private const val KEY_LAST_STREAMS = "last_working_streams_v1"
    private const val KEY_SEARCH_HISTORY = "search_history_v1"
    private const val KEY_CLIENT_ID = "origin_client_id"
    private const val KEY_ACCOUNT = "nuvio_account_json"

    const val DEFAULT_CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getOriginClientId(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_CLIENT_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "nuvio-tank-${UUID.randomUUID().toString().take(12)}"
        p.edit().putString(KEY_CLIENT_ID, created).apply()
        return created
    }

    // --- Addons ---

    fun getAddons(context: Context): List<AddonConfig> {
        val p = prefs(context)
        val raw = p.getString(KEY_ADDONS, null)

        if (raw.isNullOrBlank()) {
            val oldRaw = context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
                .getString("addons_json", null)
            if (!oldRaw.isNullOrBlank()) {
                val migrated = mutableListOf<AddonConfig>()
                runCatching {
                    val arr = JSONArray(oldRaw)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val url = o.getString("url")
                        val name = o.optString("name", "Addon")
                        migrated.add(
                            AddonConfig(
                                manifestUrl = url,
                                name = name,
                                hasStreams = url != DEFAULT_CINEMETA,
                                hasSubtitles = url != DEFAULT_CINEMETA,
                                hasMeta = url == DEFAULT_CINEMETA
                            )
                        )
                    }
                }
                if (migrated.isNotEmpty()) {
                    saveAddons(context, migrated)
                    return migrated
                }
            }
            return listOf(defaultCinemeta())
        }

        val list = mutableListOf<AddonConfig>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val cats = mutableListOf<AddonCatalogDef>()
                val cArr = o.optJSONArray("catalogs")
                if (cArr != null) {
                    for (j in 0 until cArr.length()) {
                        val c = cArr.getJSONObject(j)
                        cats.add(AddonCatalogDef(c.optString("type"), c.optString("id"), c.optString("name")))
                    }
                }
                val url = o.getString("url")
                list.add(
                    AddonConfig(
                        manifestUrl = url,
                        name = o.optString("name", "Addon"),
                        description = o.optString("desc", ""),
                        hasStreams = o.optBoolean("hasStreams", true),
                        hasSubtitles = o.optBoolean("hasSubtitles", false),
                        hasMeta = o.optBoolean("hasMeta", url == DEFAULT_CINEMETA),
                        catalogs = cats
                    )
                )
            }
        }
        return list.ifEmpty { listOf(defaultCinemeta()) }
    }

    fun defaultCinemeta() = AddonConfig(
        manifestUrl = DEFAULT_CINEMETA,
        name = "Cinemeta",
        description = "Official catalog & metadata provider",
        hasStreams = false,
        hasSubtitles = false,
        hasMeta = true
    )

    fun saveAddons(context: Context, addons: List<AddonConfig>) {
        val arr = JSONArray()
        addons.forEach { a ->
            val cArr = JSONArray()
            a.catalogs.forEach { c ->
                cArr.put(JSONObject().put("type", c.type).put("id", c.id).put("name", c.name))
            }
            arr.put(
                JSONObject()
                    .put("url", a.manifestUrl)
                    .put("name", a.name)
                    .put("desc", a.description)
                    .put("hasStreams", a.hasStreams)
                    .put("hasSubtitles", a.hasSubtitles)
                    .put("hasMeta", a.hasMeta)
                    .put("catalogs", cArr)
            )
        }
        prefs(context).edit().putString(KEY_ADDONS, arr.toString()).apply()
    }

    fun addAddon(context: Context, rawUrl: String): AddonConfig {
        val cleanUrl = rawUrl.trim()
            .replaceFirst(Regex("^stremio://", RegexOption.IGNORE_CASE), "https://")
            .let { if (it.endsWith("/manifest.json")) it else "${it.removeSuffix("/")}/manifest.json" }

        val config = fetchManifestSync(cleanUrl) ?: AddonConfig(
            manifestUrl = cleanUrl,
            name = "Custom Addon",
            hasStreams = true,
            hasSubtitles = true,
            hasMeta = false
        )

        val current = getAddons(context).filterNot { it.manifestUrl.equals(cleanUrl, ignoreCase = true) }
            .toMutableList()
        current.add(config)
        saveAddons(context, current)
        return config
    }

    fun moveAddon(context: Context, manifestUrl: String, delta: Int): Boolean {
        val list = getAddons(context).toMutableList()
        val idx = list.indexOfFirst { it.manifestUrl == manifestUrl }
        if (idx < 0) return false
        val target = idx + delta
        if (target !in list.indices) return false
        val item = list.removeAt(idx)
        list.add(target, item)
        saveAddons(context, list)
        return true
    }

    fun refreshAddonManifests(context: Context) {
        val current = getAddons(context)
        val updated = current.map { existing ->
            if (existing.manifestUrl == DEFAULT_CINEMETA) existing
            else fetchManifestSync(existing.manifestUrl) ?: existing
        }
        saveAddons(context, updated)
    }

    fun removeAddon(context: Context, url: String) {
        val updated = getAddons(context).filterNot { it.manifestUrl == url }
        saveAddons(context, updated.ifEmpty { listOf(defaultCinemeta()) })
    }

    fun fetchManifestSync(manifestUrl: String): AddonConfig? {
        return runCatching {
            val req = Request.Builder().url(manifestUrl).header("User-Agent", "NuvioTank/0.7").build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body?.string() ?: return@runCatching null
                val json = JSONObject(body)
                val name = json.optString("name").ifBlank { "Custom Addon" }
                val desc = json.optString("description", "")

                var hasStreams = false
                var hasSubtitles = false
                var hasMeta = false
                val resArr = json.optJSONArray("resources")
                if (resArr != null) {
                    for (i in 0 until resArr.length()) {
                        val entry = resArr.get(i)
                        val rName = when (entry) {
                            is String -> entry
                            is JSONObject -> entry.optString("name")
                            else -> ""
                        }
                        if (rName.equals("stream", true)) hasStreams = true
                        if (rName.equals("subtitles", true)) hasSubtitles = true
                        if (rName.equals("meta", true)) hasMeta = true
                    }
                } else {
                    hasStreams = true
                }

                val cats = mutableListOf<AddonCatalogDef>()
                val catArr = json.optJSONArray("catalogs")
                if (catArr != null) {
                    for (i in 0 until catArr.length()) {
                        val c = catArr.getJSONObject(i)
                        val cType = c.optString("type")
                        val cId = c.optString("id")
                        val cName = c.optString("name", cId)
                        val extras = c.optJSONArray("extra")
                        var requiresSearch = false
                        if (extras != null) {
                            for (e in 0 until extras.length()) {
                                val ex = extras.getJSONObject(e)
                                if (ex.optBoolean("isRequired", false)) requiresSearch = true
                            }
                        }
                        val supportedType = cType == "movie" || cType == "series" || cType == "tv" || cType == "channel"
                        if (!requiresSearch && supportedType && cId.isNotBlank()) {
                            cats.add(AddonCatalogDef(cType, cId, cName))
                        }
                    }
                }

                AddonConfig(
                    manifestUrl = manifestUrl,
                    name = name,
                    description = desc,
                    hasStreams = hasStreams,
                    hasSubtitles = hasSubtitles,
                    hasMeta = hasMeta,
                    catalogs = cats.take(12)
                )
            }
        }.getOrNull()
    }

    // --- Live TV M3U, EPG, Xtream, Custom Fonts & Last Working Streams ---

    fun getM3uUrl(context: Context): String =
        prefs(context).getString(KEY_M3U_URL, "") ?: ""

    fun setM3uUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_M3U_URL, url.trim()).apply()
    }

    fun getEpgUrl(context: Context): String =
        prefs(context).getString(KEY_EPG_URL, "") ?: ""

    fun setEpgUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_EPG_URL, url.trim()).apply()
    }

    fun getFontsDir(context: Context): File =
        File(context.filesDir, "fonts").apply { if (!exists()) mkdirs() }

    fun listCustomFonts(context: Context): List<String> {
        val files = getFontsDir(context).listFiles() ?: return emptyList()
        return files
            .filter { it.isFile && (it.name.endsWith(".ttf", true) || it.name.endsWith(".otf", true)) }
            .map { it.name }
            .sorted()
    }

    fun getCustomFontFile(context: Context, fileName: String): File? {
        if (fileName.isBlank()) return null
        val safeName = File(fileName).name
        val f = File(getFontsDir(context), safeName)
        return if (f.isFile && f.length() > 0L) f else null
    }

    fun deleteCustomFont(context: Context, fileName: String) {
        getCustomFontFile(context, fileName)?.delete()
        if (getSettings(context).customSubtitleFont == fileName) {
            updateSettings(context) { it.copy(customSubtitleFont = "") }
        }
    }

    fun saveLastWorkingStream(context: Context, contentId: String, fingerprint: String) {
        if (contentId.isBlank() || fingerprint.isBlank()) return
        val now = System.currentTimeMillis()
        val cutoff = now - (7L * 86_400_000L)
        val raw = prefs(context).getString(KEY_LAST_STREAMS, "{}") ?: "{}"
        val obj = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        obj.put(contentId, JSONObject().put("fp", fingerprint).put("ts", now))

        val kept = mutableListOf<Pair<String, JSONObject>>()
        obj.keys().forEach { k ->
            val entry = obj.optJSONObject(k)
            val ts = entry?.optLong("ts", 0L) ?: 0L
            if (entry != null && ts >= cutoff) kept.add(k to entry)
        }
        val clean = JSONObject()
        kept.sortedByDescending { it.second.optLong("ts", 0L) }.take(60).forEach { (k, v) ->
            clean.put(k, v)
        }
        prefs(context).edit().putString(KEY_LAST_STREAMS, clean.toString()).apply()
    }

    fun getLastWorkingStream(context: Context, contentId: String): String? {
        if (contentId.isBlank()) return null
        val raw = prefs(context).getString(KEY_LAST_STREAMS, null) ?: return null
        val cutoff = System.currentTimeMillis() - (7L * 86_400_000L)
        return runCatching {
            val entry = JSONObject(raw).optJSONObject(contentId) ?: return@runCatching null
            if (entry.optLong("ts", 0L) < cutoff) null
            else entry.optString("fp").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    // --- Search History ---

    fun getSearchHistory(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_SEARCH_HISTORY, null) ?: return emptyList()
        val list = mutableListOf<String>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotBlank() }?.let { list.add(it) }
            }
        }
        return list
    }

    fun recordSearchQuery(context: Context, query: String) {
        val clean = query.trim()
        if (clean.length < 2) return
        val updated = getSearchHistory(context)
            .filterNot { it.equals(clean, ignoreCase = true) }
            .toMutableList()
        updated.add(0, clean)
        val arr = JSONArray()
        updated.take(10).forEach { arr.put(it) }
        prefs(context).edit().putString(KEY_SEARCH_HISTORY, arr.toString()).apply()
    }

    fun clearSearchHistory(context: Context) {
        prefs(context).edit().remove(KEY_SEARCH_HISTORY).apply()
    }

    fun getXtreamConfig(context: Context): XtreamConfig? {
        val raw = prefs(context).getString(KEY_XTREAM, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            XtreamConfig(
                serverUrl = o.optString("server", ""),
                username = o.optString("user", ""),
                password = o.optString("pass", "")
            ).takeIf { it.isValid }
        }.getOrNull()
    }

    fun setXtreamConfig(context: Context, config: XtreamConfig?) {
        if (config == null || !config.isValid) {
            prefs(context).edit().remove(KEY_XTREAM).apply()
            return
        }
        val obj = JSONObject()
            .put("server", config.normalizedBase)
            .put("user", config.username.trim())
            .put("pass", config.password.trim())
        prefs(context).edit().putString(KEY_XTREAM, obj.toString()).apply()
    }

    fun getFavoriteChannels(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_LIVE_FAVS, null) ?: return emptySet()
        val set = LinkedHashSet<String>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let { set.add(it) }
            }
        }
        return set
    }

    fun toggleFavoriteChannel(context: Context, channelKey: String): Boolean {
        val set = getFavoriteChannels(context).toMutableSet()
        val added = if (channelKey in set) {
            set.remove(channelKey)
            false
        } else {
            set.add(channelKey)
            true
        }
        val arr = JSONArray()
        set.forEach { arr.put(it) }
        prefs(context).edit().putString(KEY_LIVE_FAVS, arr.toString()).apply()
        return added
    }

    fun getRecentChannels(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_LIVE_RECENTS, null) ?: return emptyList()
        val list = mutableListOf<String>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let { list.add(it) }
            }
        }
        return list
    }

    fun recordRecentChannel(context: Context, channelKey: String) {
        if (channelKey.isBlank()) return
        val updated = getRecentChannels(context).filterNot { it == channelKey }.toMutableList()
        updated.add(0, channelKey)
        val arr = JSONArray()
        updated.take(20).forEach { arr.put(it) }
        prefs(context).edit().putString(KEY_LIVE_RECENTS, arr.toString()).apply()
    }

    // --- Built-in YouTube Watch History ---

    fun getYouTubeHistory(context: Context): List<YouTubeVideoItem> {
        val raw = prefs(context).getString(KEY_YT_HISTORY, null) ?: return emptyList()
        val list = mutableListOf<YouTubeVideoItem>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val vid = o.optString("id")
                if (vid.isBlank()) continue
                list.add(
                    YouTubeVideoItem(
                        videoId = vid,
                        url = o.optString("url", "https://www.youtube.com/watch?v=$vid"),
                        title = o.optString("title", "YouTube Video"),
                        channelName = o.optString("channel", ""),
                        thumbnailUrl = o.optString("thumb").takeIf { it.startsWith("http") },
                        durationSec = o.optLong("dur", 0L),
                        metaLine = o.optString("meta", ""),
                        isLive = o.optBoolean("live", false)
                    )
                )
            }
        }
        return list
    }

    fun recordYouTubeHistory(context: Context, item: YouTubeVideoItem) {
        if (item.videoId.isBlank()) return
        val updated = getYouTubeHistory(context).filterNot { it.videoId == item.videoId }.toMutableList()
        updated.add(0, item)
        val arr = JSONArray()
        updated.take(30).forEach { v ->
            arr.put(
                JSONObject()
                    .put("id", v.videoId)
                    .put("url", v.url)
                    .put("title", v.title)
                    .put("channel", v.channelName)
                    .put("thumb", v.thumbnailUrl ?: "")
                    .put("dur", v.durationSec)
                    .put("meta", v.metaLine)
                    .put("live", v.isLive)
            )
        }
        prefs(context).edit().putString(KEY_YT_HISTORY, arr.toString()).apply()
    }

    fun getYouTubeOAuthCreds(context: Context): YouTubeOAuthCreds? {
        val raw = prefs(context).getString(KEY_YT_OAUTH_CREDS, null)
        val saved = if (!raw.isNullOrBlank()) {
            runCatching {
                val o = JSONObject(raw)
                YouTubeOAuthCreds(
                    clientId = o.optString("clientId", "").trim(),
                    clientSecret = o.optString("clientSecret", "").trim()
                ).takeIf { it.isValid }
            }.getOrNull()
        } else null
        if (saved != null) return saved

        return YouTubeOAuthCreds(
            clientId = BuildConfig.YT_OAUTH_CLIENT_ID.trim(),
            clientSecret = BuildConfig.YT_OAUTH_CLIENT_SECRET.trim()
        ).takeIf { it.isValid }
    }

    fun setYouTubeOAuthCreds(context: Context, creds: YouTubeOAuthCreds?) {
        if (creds == null || !creds.isValid) {
            prefs(context).edit().remove(KEY_YT_OAUTH_CREDS).apply()
            return
        }
        val obj = JSONObject()
            .put("clientId", creds.clientId.trim())
            .put("clientSecret", creds.clientSecret.trim())
        prefs(context).edit().putString(KEY_YT_OAUTH_CREDS, obj.toString()).apply()
    }

    fun getYouTubeAuthSession(context: Context): YouTubeAuthSession? {
        val raw = prefs(context).getString(KEY_YT_AUTH_SESSION, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val refresh = o.optString("refresh", "")
            val access = o.optString("access", "")
            if (refresh.isBlank() && access.isBlank()) return@runCatching null
            YouTubeAuthSession(
                accessToken = access,
                refreshToken = refresh,
                expiresAtMs = o.optLong("expiresAt", 0L),
                accountLabel = o.optString("label", "Signed In")
            )
        }.getOrNull()
    }

    fun saveYouTubeAuthSession(context: Context, session: YouTubeAuthSession?) {
        if (session == null) {
            prefs(context).edit().remove(KEY_YT_AUTH_SESSION).apply()
            return
        }
        val obj = JSONObject()
            .put("access", session.accessToken)
            .put("refresh", session.refreshToken)
            .put("expiresAt", session.expiresAtMs)
            .put("label", session.accountLabel)
        prefs(context).edit().putString(KEY_YT_AUTH_SESSION, obj.toString()).apply()
    }

    // --- Nuvio Account Session ---

    fun getAccountSession(context: Context): NuvioAccountSession? {
        val raw = prefs(context).getString(KEY_ACCOUNT, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val profiles = mutableListOf<NuvioProfile>()
            val pArr = o.optJSONArray("profiles")
            if (pArr != null) {
                for (i in 0 until pArr.length()) {
                    val p = pArr.getJSONObject(i)
                    profiles.add(
                        NuvioProfile(
                            profileIndex = p.optInt("idx", 1),
                            name = p.optString("name", "Profile ${i + 1}"),
                            usesPrimaryAddons = p.optBoolean("primaryAddons", false)
                        )
                    )
                }
            }
            NuvioAccountSession(
                email = o.getString("email"),
                accessToken = o.getString("access"),
                refreshToken = o.getString("refresh"),
                activeProfileIndex = o.optInt("activeProfile", 1),
                profiles = profiles.ifEmpty { listOf(NuvioProfile(1, "Main", false)) }
            )
        }.getOrNull()
    }

    fun saveAccountSession(context: Context, session: NuvioAccountSession?) {
        if (session == null) {
            prefs(context).edit().remove(KEY_ACCOUNT).apply()
            return
        }
        val pArr = JSONArray()
        session.profiles.forEach { p ->
            pArr.put(
                JSONObject()
                    .put("idx", p.profileIndex)
                    .put("name", p.name)
                    .put("primaryAddons", p.usesPrimaryAddons)
            )
        }
        val obj = JSONObject()
            .put("email", session.email)
            .put("access", session.accessToken)
            .put("refresh", session.refreshToken)
            .put("activeProfile", session.activeProfileIndex)
            .put("profiles", pArr)
        prefs(context).edit().putString(KEY_ACCOUNT, obj.toString()).apply()
    }

    // --- Continue Watching / History ---

    fun getContinueWatching(context: Context): List<WatchProgress> {
        val raw = prefs(context).getString(KEY_HISTORY, null) ?: return emptyList()
        val list = mutableListOf<WatchProgress>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    WatchProgress(
                        contentId = o.getString("contentId"),
                        type = o.getString("type"),
                        name = o.optString("name", ""),
                        poster = o.optString("poster").takeIf { it.isNotBlank() },
                        videoId = o.getString("videoId"),
                        season = o.optInt("season", 0),
                        episode = o.optInt("episode", 0),
                        episodeTitle = o.optString("episodeTitle", ""),
                        positionMs = o.optLong("positionMs", 0L),
                        durationMs = o.optLong("durationMs", 0L),
                        updatedAt = o.optLong("updatedAt", 0L)
                    )
                )
            }
        }
        return list.sortedByDescending { it.updatedAt }
    }

    fun getProgressForContent(context: Context, contentId: String): WatchProgress? =
        getContinueWatching(context).firstOrNull { it.contentId == contentId }

    fun getProgressMapForContent(context: Context, contentId: String): Map<String, WatchProgress> {
        val raw = prefs(context).getString("ep_progress_$contentId", null) ?: return emptyMap()
        val map = mutableMapOf<String, WatchProgress>()
        runCatching {
            val obj = JSONObject(raw)
            obj.keys().forEach { vid ->
                val o = obj.getJSONObject(vid)
                map[vid] = WatchProgress(
                    contentId = contentId,
                    type = "series",
                    name = "",
                    poster = null,
                    videoId = vid,
                    positionMs = o.optLong("pos", 0L),
                    durationMs = o.optLong("dur", 0L),
                    updatedAt = o.optLong("ts", 0L)
                )
            }
        }
        return map
    }

    private fun persistContinueWatchingList(context: Context, items: List<WatchProgress>) {
        val arr = JSONArray()
        items.sortedByDescending { it.updatedAt }.take(40).forEach { w ->
            arr.put(
                JSONObject()
                    .put("contentId", w.contentId)
                    .put("type", w.type)
                    .put("name", w.name)
                    .put("poster", w.poster ?: "")
                    .put("videoId", w.videoId)
                    .put("season", w.season)
                    .put("episode", w.episode)
                    .put("episodeTitle", w.episodeTitle)
                    .put("positionMs", w.positionMs)
                    .put("durationMs", w.durationMs)
                    .put("updatedAt", w.updatedAt)
            )
        }
        prefs(context).edit().putString(KEY_HISTORY, arr.toString()).apply()
    }

    fun saveWatchProgress(
        context: Context,
        progress: WatchProgress,
        preserveTimestamp: Boolean = false
    ) {
        if (progress.contentId.isBlank() || progress.durationMs <= 0L) return

        val ts = if (preserveTimestamp && progress.updatedAt > 0L) progress.updatedAt else System.currentTimeMillis()
        val prev = getProgressForContent(context, progress.contentId)
        val mergedName = progress.name.ifBlank { prev?.name.orEmpty() }
        val mergedPoster = progress.poster ?: prev?.poster
        val finalProgress = progress.copy(name = mergedName, poster = mergedPoster, updatedAt = ts)

        // Only replace the top Continue Watching entry if this event is newer (or local)
        val existingList = getContinueWatching(context)
        if (!preserveTimestamp || prev == null || ts >= prev.updatedAt) {
            val updated = existingList.filterNot { it.contentId == progress.contentId }.toMutableList()
            updated.add(0, finalProgress)
            persistContinueWatchingList(context, updated)
        } else if (prev.name.isBlank() && mergedName.isNotBlank()) {
            updateWatchProgressMeta(context, progress.contentId, mergedName, mergedPoster)
        }

        if (progress.type == "series") {
            val key = "ep_progress_${progress.contentId}"
            val obj = runCatching { JSONObject(prefs(context).getString(key, "{}") ?: "{}") }
                .getOrDefault(JSONObject())
            obj.put(
                progress.videoId,
                JSONObject()
                    .put("pos", progress.positionMs)
                    .put("dur", progress.durationMs)
                    .put("ts", ts)
            )
            prefs(context).edit().putString(key, obj.toString()).apply()
        }
    }

    fun updateWatchProgressMeta(context: Context, contentId: String, name: String, poster: String?) {
        val current = getContinueWatching(context)
        var changed = false
        val updated = current.map { w ->
            if (w.contentId == contentId) {
                changed = true
                w.copy(
                    name = name.ifBlank { w.name },
                    poster = poster ?: w.poster
                )
            } else w
        }
        if (changed) persistContinueWatchingList(context, updated)
    }

    fun removeContinueWatching(context: Context, contentId: String) {
        val existing = getProgressForContent(context, contentId)
        val remaining = getContinueWatching(context).filterNot { it.contentId == contentId }
        persistContinueWatchingList(context, remaining)
        if (existing != null) {
            NuvioCloudSync.deleteWatchProgressAsync(context, existing.progressKey)
        }
    }

    fun markContentWatched(
        context: Context,
        contentId: String,
        type: String,
        name: String,
        poster: String?,
        videoId: String = contentId,
        season: Int = 0,
        episode: Int = 0,
        episodeTitle: String = ""
    ) {
        val completed = WatchProgress(
            contentId = contentId,
            type = type,
            name = name,
            poster = poster,
            videoId = videoId,
            season = season,
            episode = episode,
            episodeTitle = episodeTitle,
            positionMs = 1_000_000L,
            durationMs = 1_000_000L
        )
        saveWatchProgress(context, completed)
        NuvioCloudSync.pushWatchProgressAsync(context, completed)
    }

    // --- Library / Watchlist ---

    fun getLibrary(context: Context): List<LibraryEntry> {
        val raw = prefs(context).getString(KEY_LIBRARY, null) ?: return emptyList()
        val list = mutableListOf<LibraryEntry>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    LibraryEntry(
                        id = o.getString("id"),
                        type = o.getString("type"),
                        name = o.getString("name"),
                        poster = o.optString("poster").takeIf { it.isNotBlank() },
                        releaseInfo = o.optString("year", "")
                    )
                )
            }
        }
        return list
    }

    fun saveLibrary(context: Context, entries: List<LibraryEntry>) {
        val arr = JSONArray()
        entries.distinctBy { it.id }.take(250).forEach { item ->
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("type", item.type)
                    .put("name", item.name)
                    .put("poster", item.poster ?: "")
                    .put("year", item.releaseInfo)
            )
        }
        prefs(context).edit().putString(KEY_LIBRARY, arr.toString()).apply()
    }

    fun isInLibrary(context: Context, id: String): Boolean =
        getLibrary(context).any { it.id == id }

    fun toggleLibrary(context: Context, entry: LibraryEntry): Boolean {
        val current = getLibrary(context).toMutableList()
        val removed = current.removeAll { it.id == entry.id }
        if (!removed) current.add(0, entry)
        saveLibrary(context, current)
        val added = !removed
        NuvioCloudSync.pushLibraryItemAsync(context, entry, added)
        return added
    }

    // --- Settings ---

    fun getSettings(context: Context): TankSettings {
        val p = prefs(context)
        return TankSettings(
            useExternalPlayer = p.getBoolean("set_ext_player", false),
            hardwareAwareSort = p.getBoolean("set_hw_sort", true),
            autoFailover = p.getBoolean("set_failover", true),
            subtitleSizeSp = p.getFloat("set_sub_size", 20f),
            subtitleYellow = p.getBoolean("set_sub_yellow", false),
            subtitleEdgeStyle = p.getInt("set_sub_edge", 0),
            subtitleBold = p.getBoolean("set_sub_bold", true),
            subtitleBottomMarginLevel = p.getInt("set_sub_margin", 1).coerceIn(0, 2),
            nightMode = p.getBoolean("set_night_mode", false),
            aspectMode = p.getInt("set_aspect_mode", 0),
            appVolumePercent = p.getInt("set_app_vol", 100).coerceIn(0, 200),
            preferredAudioLang = p.getString("set_audio_lang", "en") ?: "en",
            skipAudioDescription = p.getBoolean("set_skip_ad", true),
            preferredSubLang = p.getString("set_sub_lang", "en") ?: "en",
            preferFfmpegAudio = p.getBoolean("set_prefer_ffmpeg", true),
            enableSkipIntro = p.getBoolean("set_skip_intro", true),
            autoSkipIntro = p.getBoolean("set_auto_skip_intro", false),
            enableSponsorBlock = p.getBoolean("set_sponsorblock", true),
            enableDeArrow = p.getBoolean("set_dearrow", true),
            cloudPushEnabled = p.getBoolean("set_cloud_push_v7", true),
            dohProvider = p.getString("set_doh_provider", "system") ?: "system",
            customSubtitleFont = p.getString("set_custom_font", "") ?: "",
            accentColor = p.getString("set_accent_color", "cyan") ?: "cyan",
            showHeroOnHome = p.getBoolean("set_home_hero", true),
            showContinueWatchingOnHome = p.getBoolean("set_home_cw", true),
            showPopularMoviesOnHome = p.getBoolean("set_home_movies", true),
            showPopularSeriesOnHome = p.getBoolean("set_home_series", true),
            showAddonCatalogsOnHome = p.getBoolean("set_home_addon_cats", true),
            showLiveTvTab = p.getBoolean("set_show_livetv", true),
            showStreamInfoOnStart = p.getBoolean("set_stream_info_banner", true)
        )
    }

    fun updateSettings(context: Context, transform: (TankSettings) -> TankSettings): TankSettings {
        val next = transform(getSettings(context))
        prefs(context).edit()
            .putBoolean("set_ext_player", next.useExternalPlayer)
            .putBoolean("set_hw_sort", next.hardwareAwareSort)
            .putBoolean("set_failover", next.autoFailover)
            .putFloat("set_sub_size", next.subtitleSizeSp)
            .putBoolean("set_sub_yellow", next.subtitleYellow)
            .putInt("set_sub_edge", next.subtitleEdgeStyle)
            .putBoolean("set_sub_bold", next.subtitleBold)
            .putInt("set_sub_margin", next.subtitleBottomMarginLevel.coerceIn(0, 2))
            .putBoolean("set_night_mode", next.nightMode)
            .putInt("set_aspect_mode", next.aspectMode)
            .putInt("set_app_vol", next.appVolumePercent.coerceIn(0, 200))
            .putString("set_audio_lang", next.preferredAudioLang)
            .putBoolean("set_skip_ad", next.skipAudioDescription)
            .putString("set_sub_lang", next.preferredSubLang)
            .putBoolean("set_prefer_ffmpeg", next.preferFfmpegAudio)
            .putBoolean("set_skip_intro", next.enableSkipIntro)
            .putBoolean("set_auto_skip_intro", next.autoSkipIntro)
            .putBoolean("set_sponsorblock", next.enableSponsorBlock)
            .putBoolean("set_dearrow", next.enableDeArrow)
            .putBoolean("set_cloud_push_v7", next.cloudPushEnabled)
            .putString("set_doh_provider", next.dohProvider)
            .putString("set_custom_font", next.customSubtitleFont)
            .putString("set_accent_color", next.accentColor)
            .putBoolean("set_home_hero", next.showHeroOnHome)
            .putBoolean("set_home_cw", next.showContinueWatchingOnHome)
            .putBoolean("set_home_movies", next.showPopularMoviesOnHome)
            .putBoolean("set_home_series", next.showPopularSeriesOnHome)
            .putBoolean("set_home_addon_cats", next.showAddonCatalogsOnHome)
            .putBoolean("set_show_livetv", next.showLiveTvTab)
            .putBoolean("set_stream_info_banner", next.showStreamInfoOnStart)
            .apply()
        return next
    }

    // --- 1-Click JSON Backup & Restore (Optional AES-GCM PIN Encryption) ---

    fun exportBackupJson(context: Context, pin: String = ""): String {
        val p = prefs(context)
        val s = getSettings(context)
        val root = JSONObject()
            .put("version", 7)
            .put("m3uUrl", getM3uUrl(context))
            .put("epgUrl", getEpgUrl(context))
            .put("addons", JSONArray(p.getString(KEY_ADDONS, "[]") ?: "[]"))
            .put("library", JSONArray(p.getString(KEY_LIBRARY, "[]") ?: "[]"))
            .put("liveFavorites", JSONArray(p.getString(KEY_LIVE_FAVS, "[]") ?: "[]"))

        getXtreamConfig(context)?.let { x ->
            root.put(
                "xtream",
                JSONObject()
                    .put("server", x.normalizedBase)
                    .put("user", x.username)
                    .put("pass", x.password)
            )
        }

        root.put(
            "settings",
            JSONObject()
                .put("useExternalPlayer", s.useExternalPlayer)
                .put("hardwareAwareSort", s.hardwareAwareSort)
                .put("autoFailover", s.autoFailover)
                .put("subtitleSizeSp", s.subtitleSizeSp.toDouble())
                .put("subtitleYellow", s.subtitleYellow)
                .put("subtitleEdgeStyle", s.subtitleEdgeStyle)
                .put("subtitleBold", s.subtitleBold)
                .put("subtitleBottomMarginLevel", s.subtitleBottomMarginLevel)
                .put("nightMode", s.nightMode)
                .put("aspectMode", s.aspectMode)
                .put("appVolumePercent", s.appVolumePercent)
                .put("preferredAudioLang", s.preferredAudioLang)
                .put("skipAudioDescription", s.skipAudioDescription)
                .put("preferredSubLang", s.preferredSubLang)
                .put("preferFfmpegAudio", s.preferFfmpegAudio)
                .put("enableSkipIntro", s.enableSkipIntro)
                .put("autoSkipIntro", s.autoSkipIntro)
                .put("enableSponsorBlock", s.enableSponsorBlock)
                .put("enableDeArrow", s.enableDeArrow)
                .put("cloudPushEnabled", s.cloudPushEnabled)
                .put("dohProvider", s.dohProvider)
                .put("customSubtitleFont", s.customSubtitleFont)
                .put("accentColor", s.accentColor)
                .put("showHeroOnHome", s.showHeroOnHome)
                .put("showContinueWatchingOnHome", s.showContinueWatchingOnHome)
                .put("showPopularMoviesOnHome", s.showPopularMoviesOnHome)
                .put("showPopularSeriesOnHome", s.showPopularSeriesOnHome)
                .put("showAddonCatalogsOnHome", s.showAddonCatalogsOnHome)
                .put("showLiveTvTab", s.showLiveTvTab)
                .put("showStreamInfoOnStart", s.showStreamInfoOnStart)
        )
        val plain = root.toString(2)
        return if (pin.isNotBlank()) encryptWithPin(plain, pin) else plain
    }

    fun importBackupJson(context: Context, rawInput: String, pin: String = ""): Pair<Boolean, String> {
        return runCatching {
            val trimmed = rawInput.trim()
            val outer = JSONObject(trimmed)
            val root = if (outer.optBoolean("encrypted", false)) {
                if (pin.isBlank()) return false to "This backup is PIN-encrypted — enter your PIN to restore."
                val decrypted = decryptWithPin(outer, pin)
                    ?: return false to "Incorrect PIN or corrupted encrypted backup."
                JSONObject(decrypted)
            } else {
                outer
            }

            val p = prefs(context).edit()
            if (root.has("m3uUrl")) p.putString(KEY_M3U_URL, root.optString("m3uUrl", ""))
            if (root.has("epgUrl")) p.putString(KEY_EPG_URL, root.optString("epgUrl", ""))
            root.optJSONArray("addons")?.let { if (it.length() > 0) p.putString(KEY_ADDONS, it.toString()) }
            root.optJSONArray("library")?.let { p.putString(KEY_LIBRARY, it.toString()) }
            root.optJSONArray("liveFavorites")?.let { p.putString(KEY_LIVE_FAVS, it.toString()) }
            p.apply()

            root.optJSONObject("xtream")?.let { x ->
                setXtreamConfig(
                    context,
                    XtreamConfig(x.optString("server"), x.optString("user"), x.optString("pass"))
                )
            }

            root.optJSONObject("settings")?.let { s ->
                val updated = updateSettings(context) { cur ->
                    cur.copy(
                        useExternalPlayer = s.optBoolean("useExternalPlayer", cur.useExternalPlayer),
                        hardwareAwareSort = s.optBoolean("hardwareAwareSort", cur.hardwareAwareSort),
                        autoFailover = s.optBoolean("autoFailover", cur.autoFailover),
                        subtitleSizeSp = s.optDouble("subtitleSizeSp", cur.subtitleSizeSp.toDouble()).toFloat(),
                        subtitleYellow = s.optBoolean("subtitleYellow", cur.subtitleYellow),
                        subtitleEdgeStyle = s.optInt("subtitleEdgeStyle", cur.subtitleEdgeStyle),
                        subtitleBold = s.optBoolean("subtitleBold", cur.subtitleBold),
                        subtitleBottomMarginLevel = s.optInt("subtitleBottomMarginLevel", cur.subtitleBottomMarginLevel),
                        nightMode = s.optBoolean("nightMode", cur.nightMode),
                        aspectMode = s.optInt("aspectMode", cur.aspectMode),
                        appVolumePercent = s.optInt("appVolumePercent", cur.appVolumePercent),
                        preferredAudioLang = s.optString("preferredAudioLang", cur.preferredAudioLang),
                        skipAudioDescription = s.optBoolean("skipAudioDescription", cur.skipAudioDescription),
                        preferredSubLang = s.optString("preferredSubLang", cur.preferredSubLang),
                        preferFfmpegAudio = s.optBoolean("preferFfmpegAudio", cur.preferFfmpegAudio),
                        enableSkipIntro = s.optBoolean("enableSkipIntro", cur.enableSkipIntro),
                        autoSkipIntro = s.optBoolean("autoSkipIntro", cur.autoSkipIntro),
                        enableSponsorBlock = s.optBoolean("enableSponsorBlock", cur.enableSponsorBlock),
                        enableDeArrow = s.optBoolean("enableDeArrow", cur.enableDeArrow),
                        cloudPushEnabled = s.optBoolean("cloudPushEnabled", cur.cloudPushEnabled),
                        dohProvider = s.optString("dohProvider", cur.dohProvider),
                        customSubtitleFont = s.optString("customSubtitleFont", cur.customSubtitleFont),
                        accentColor = s.optString("accentColor", cur.accentColor),
                        showHeroOnHome = s.optBoolean("showHeroOnHome", cur.showHeroOnHome),
                        showContinueWatchingOnHome = s.optBoolean("showContinueWatchingOnHome", cur.showContinueWatchingOnHome),
                        showPopularMoviesOnHome = s.optBoolean("showPopularMoviesOnHome", cur.showPopularMoviesOnHome),
                        showPopularSeriesOnHome = s.optBoolean("showPopularSeriesOnHome", cur.showPopularSeriesOnHome),
                        showAddonCatalogsOnHome = s.optBoolean("showAddonCatalogsOnHome", cur.showAddonCatalogsOnHome),
                        showLiveTvTab = s.optBoolean("showLiveTvTab", cur.showLiveTvTab),
                        showStreamInfoOnStart = s.optBoolean("showStreamInfoOnStart", cur.showStreamInfoOnStart)
                    )
                }
                ThemeColors.applyAccent(updated.accentColor)
            }
            NetworkClient.rebuildForDnsChange()
            LiveTvEngine.clearCache()
            true to "Backup restored successfully"
        }.getOrElse { e ->
            false to "Invalid backup JSON: ${e.message}"
        }
    }

    private fun deriveAesKey(pin: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        val spec = PBEKeySpec(pin.toCharArray(), salt, 65_536, 256)
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    private fun encryptWithPin(plainText: String, pin: String): String {
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val key = deriveAesKey(pin, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("encrypted", true)
            .put("kdf", "PBKDF2WithHmacSHA1")
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(ct, Base64.NO_WRAP))
            .toString(2)
    }

    private fun decryptWithPin(envelope: JSONObject, pin: String): String? = runCatching {
        val salt = Base64.decode(envelope.getString("salt"), Base64.NO_WRAP)
        val iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)
        val ct = Base64.decode(envelope.getString("data"), Base64.NO_WRAP)
        val key = deriveAesKey(pin, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()
}
