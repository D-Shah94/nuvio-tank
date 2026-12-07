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

data class TankSettings(
    val useExternalPlayer: Boolean = false,
    val hardwareAwareSort: Boolean = true,
    val autoFailover: Boolean = true,
    val subtitleSizeSp: Float = 21f,       // 18f (Small), 21f (Medium), 25f (Large), 29f (XL)
    val subtitleYellow: Boolean = false,   // false = Crisp White, true = Cinema Yellow
    val subtitleEdgeStyle: Int = 0,        // 0 = Crisp Outline, 1 = Drop Shadow, 2 = Subtle Box
    val volumeBoostMaxStep: Int = 10,      // 0..10 (each step = +10%, max +100% / +12dB)
    val nightMode: Boolean = false,
    val aspectMode: Int = 0                // 0 = Fit, 1 = Zoom, 2 = Fill
)

object TankStorage {
    private const val PREFS = "nuvio_tank_v2"
    private const val LEGACY_PREFS = "nuvio_tank_prefs"
    private const val KEY_ADDONS = "addons_v2"
    private const val KEY_HISTORY = "watch_history"
    private const val KEY_LIBRARY = "library_items"

    const val DEFAULT_CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // --- Addons ---

    fun getAddons(context: Context): List<AddonConfig> {
        val p = prefs(context)
        var raw = p.getString(KEY_ADDONS, null)

        // One-time migration from v0.1 preferences so you keep your AIOStreams install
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
                        cats.add(
                            AddonCatalogDef(
                                type = c.optString("type"),
                                id = c.optString("id"),
                                name = c.optString("name")
                            )
                        )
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

    private fun defaultCinemeta() = AddonConfig(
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

    private fun fetchManifestSync(manifestUrl: String): AddonConfig? {
        return runCatching {
            val req = Request.Builder().url(manifestUrl).header("User-Agent", "NuvioTank/0.2").build()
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
                        // Skip search-only catalogs that require a mandatory search param
                        val extras = c.optJSONArray("extra")
                        var requiresSearch = false
                        if (extras != null) {
                            for (e in 0 until extras.length()) {
                                val ex = extras.getJSONObject(e)
                                if (ex.optBoolean("isRequired", false)) requiresSearch = true
                            }
                        }
                        if (!requiresSearch && (cType == "movie" || cType == "series") && cId.isNotBlank()) {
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
                    catalogs = cats.take(4)
                )
            }
        }.getOrNull()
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

        // Update home Continue Watching list (keep latest 24 entries)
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

        // Also store per-episode progress for series checkmarks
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

    fun removeFromContinueWatching(context: Context, contentId: String) {
        val remaining = getContinueWatching(context).filterNot { it.contentId == contentId }
        val arr = JSONArray()
        remaining.forEach { w ->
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

    fun isInLibrary(context: Context, id: String): Boolean =
        getLibrary(context).any { it.id == id }

    fun toggleLibrary(context: Context, entry: LibraryEntry): Boolean {
        val current = getLibrary(context).toMutableList()
        val removed = current.removeAll { it.id == entry.id }
        if (!removed) current.add(0, entry)

        val arr = JSONArray()
        current.forEach { item ->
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
        return !removed
    }

    // --- Settings ---

    fun getSettings(context: Context): TankSettings {
        val p = prefs(context)
        return TankSettings(
            useExternalPlayer = p.getBoolean("set_ext_player", false),
            hardwareAwareSort = p.getBoolean("set_hw_sort", true),
            autoFailover = p.getBoolean("set_failover", true),
            subtitleSizeSp = p.getFloat("set_sub_size", 21f),
            subtitleYellow = p.getBoolean("set_sub_yellow", false),
            subtitleEdgeStyle = p.getInt("set_sub_edge", 0),
            volumeBoostMaxStep = p.getInt("set_boost_max", 10),
            nightMode = p.getBoolean("set_night_mode", false),
            aspectMode = p.getInt("set_aspect_mode", 0)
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
            .putInt("set_boost_max", next.volumeBoostMaxStep)
            .putBoolean("set_night_mode", next.nightMode)
            .putInt("set_aspect_mode", next.aspectMode)
            .apply()
        return next
    }
}
