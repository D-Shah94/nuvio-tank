package com.nuvio.tank

import android.content.Context
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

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
    val catalogs: List<AddonCatalogDef> = emptyList()
) {
    val baseUrl: String
        get() = manifestUrl.trim().removeSuffix("/").removeSuffix("/manifest.json")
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

data class TankSettings(
    val useExternalPlayer: Boolean = false,
    val hardwareAwareSort: Boolean = true,
    val autoFailover: Boolean = true,
    val subtitleSizeSp: Float = 20f,         // 14, 16, 18, 20, 22, 24, 28
    val subtitleYellow: Boolean = false,
    val subtitleEdgeStyle: Int = 0,          // 0 = Crisp Outline, 1 = Drop Shadow, 2 = Subtle Box
    val nightMode: Boolean = false,          // Real EQ bass cut + vocal clarity boost
    val aspectMode: Int = 0,                 // 0 = Fit, 1 = Zoom, 2 = Fill
    val appVolumePercent: Int = 100,         // 0..200 (0-100 ExoPlayer curve, 105-200 LoudnessEnhancer)
    val preferredAudioLang: String = "en",   // "en", "ja", "es", "fr", "hi", "de", "auto"
    val skipAudioDescription: Boolean = true,
    val preferredSubLang: String = "en"      // "en", "off", "es", "fr", "ar", "auto"
)

object TankStorage {
    private const val PREFS = "nuvio_tank_v2"
    private const val LEGACY_PREFS = "nuvio_tank_prefs"
    private const val KEY_ADDONS = "addons_v2"
    private const val KEY_HISTORY = "watch_history"
    private const val KEY_LIBRARY = "library_items"
    private const val KEY_M3U_URL = "iptv_m3u_url"
    private const val KEY_ACCOUNT = "nuvio_account_json"

    const val DEFAULT_CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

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
                                hasSubtitles = url != DEFAULT_CINEMETA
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
                list.add(
                    AddonConfig(
                        manifestUrl = o.getString("url"),
                        name = o.optString("name", "Addon"),
                        description = o.optString("desc", ""),
                        hasStreams = o.optBoolean("hasStreams", true),
                        hasSubtitles = o.optBoolean("hasSubtitles", false),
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
        hasSubtitles = false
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
            hasSubtitles = true
        )

        val current = getAddons(context).filterNot { it.manifestUrl.equals(cleanUrl, ignoreCase = true) }
            .toMutableList()
        current.add(config)
        saveAddons(context, current)
        return config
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
            val req = Request.Builder().url(manifestUrl).header("User-Agent", "NuvioTank/0.4").build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body?.string() ?: return@runCatching null
                val json = JSONObject(body)
                val name = json.optString("name").ifBlank { "Custom Addon" }
                val desc = json.optString("description", "")

                var hasStreams = false
                var hasSubtitles = false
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
                    catalogs = cats.take(8)
                )
            }
        }.getOrNull()
    }

    // --- Live TV M3U URL ---

    fun getM3uUrl(context: Context): String =
        prefs(context).getString(KEY_M3U_URL, "") ?: ""

    fun setM3uUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_M3U_URL, url.trim()).apply()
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
                        name = o.getString("name"),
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

    fun saveWatchProgress(context: Context, progress: WatchProgress) {
        if (progress.contentId.isBlank() || progress.durationMs <= 0L) return

        val existing = getContinueWatching(context)
            .filterNot { it.contentId == progress.contentId }
            .toMutableList()
        existing.add(0, progress.copy(updatedAt = System.currentTimeMillis()))

        val arr = JSONArray()
        existing.take(24).forEach { w ->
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

        if (progress.type == "series") {
            val key = "ep_progress_${progress.contentId}"
            val obj = runCatching { JSONObject(prefs(context).getString(key, "{}") ?: "{}") }
                .getOrDefault(JSONObject())
            obj.put(
                progress.videoId,
                JSONObject()
                    .put("pos", progress.positionMs)
                    .put("dur", progress.durationMs)
                    .put("ts", System.currentTimeMillis())
            )
            prefs(context).edit().putString(key, obj.toString()).apply()
        }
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
        entries.distinctBy { it.id }.take(200).forEach { item ->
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
        return !removed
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
            nightMode = p.getBoolean("set_night_mode", false),
            aspectMode = p.getInt("set_aspect_mode", 0),
            appVolumePercent = p.getInt("set_app_vol", 100).coerceIn(0, 200),
            preferredAudioLang = p.getString("set_audio_lang", "en") ?: "en",
            skipAudioDescription = p.getBoolean("set_skip_ad", true),
            preferredSubLang = p.getString("set_sub_lang", "en") ?: "en"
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
            .putBoolean("set_night_mode", next.nightMode)
            .putInt("set_aspect_mode", next.aspectMode)
            .putInt("set_app_vol", next.appVolumePercent.coerceIn(0, 200))
            .putString("set_audio_lang", next.preferredAudioLang)
            .putBoolean("set_skip_ad", next.skipAudioDescription)
            .putString("set_sub_lang", next.preferredSubLang)
            .apply()
        return next
    }
}
