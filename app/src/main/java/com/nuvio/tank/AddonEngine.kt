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

data class AddonConfig(
    val manifestUrl: String,
    val name: String
) {
    val baseUrl: String
        get() = manifestUrl.trim().removeSuffix("/").removeSuffix("/manifest.json")
}

data class MetaItem(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val description: String = "",
    val releaseInfo: String = ""
)

data class EpisodeItem(
    val id: String,
    val title: String,
    val season: Int,
    val episode: Int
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
    val headers: Map<String, String>
)

object AddonStore {
    private const val PREFS = "nuvio_tank_prefs"
    private const val KEY_ADDONS = "addons_json"
    private const val KEY_EXTERNAL_PLAYER = "use_external_player"

    const val DEFAULT_CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"

    fun getAddons(context: Context): List<AddonConfig> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ADDONS, null)
        if (raw.isNullOrBlank()) {
            return listOf(AddonConfig(DEFAULT_CINEMETA, "Cinemeta"))
        }
        val list = mutableListOf<AddonConfig>()
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(AddonConfig(obj.getString("url"), obj.optString("name", "Addon")))
        }
        return list.ifEmpty { listOf(AddonConfig(DEFAULT_CINEMETA, "Cinemeta")) }
    }

    fun saveAddons(context: Context, addons: List<AddonConfig>) {
        val arr = JSONArray()
        addons.forEach {
            arr.put(JSONObject().put("url", it.manifestUrl).put("name", it.name))
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ADDONS, arr.toString()).apply()
    }

    fun addAddon(context: Context, rawUrl: String): AddonConfig {
        val cleanUrl = rawUrl.trim().let {
            if (it.endsWith("/manifest.json")) it else "${it.removeSuffix("/")}/manifest.json"
        }
        val name = runCatching {
            val json = fetchJsonSync(cleanUrl)
            json?.optString("name")?.takeIf { it.isNotBlank() } ?: "Custom Addon"
        }.getOrDefault("Custom Addon")

        val current = getAddons(context).toMutableList()
        if (current.none { it.manifestUrl.equals(cleanUrl, ignoreCase = true) }) {
            current.add(AddonConfig(cleanUrl, name))
            saveAddons(context, current)
        }
        return AddonConfig(cleanUrl, name)
    }

    fun removeAddon(context: Context, url: String) {
        val updated = getAddons(context).filterNot { it.manifestUrl == url }
        saveAddons(context, updated)
    }

    fun useExternalPlayer(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_EXTERNAL_PLAYER, false)

    fun setExternalPlayer(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_EXTERNAL_PLAYER, enabled).apply()
    }

    private fun fetchJsonSync(url: String): JSONObject? {
        val req = Request.Builder().url(url).header("User-Agent", "NuvioTank/0.1").build()
        NetworkClient.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            return JSONObject(body)
        }
    }
}

object AddonEngine {
    private suspend fun getJson(url: String): JSONObject? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "NuvioTank/0.1").build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string()?.let { JSONObject(it) }
            }
        }.getOrNull()
    }

    suspend fun fetchCatalog(type: String, searchQuery: String? = null): List<MetaItem> {
        val base = AddonStore.DEFAULT_CINEMETA.removeSuffix("/manifest.json")
        val url = if (searchQuery.isNullOrBlank()) {
            "$base/catalog/$type/top.json"
        } else {
            val encoded = URLEncoder.encode(searchQuery.trim(), "UTF-8").replace("+", "%20")
            "$base/catalog/$type/top/search=$encoded.json"
        }
        val json = getJson(url) ?: return emptyList()
        val metas = json.optJSONArray("metas") ?: return emptyList()
        val result = mutableListOf<MetaItem>()
        for (i in 0 until metas.length()) {
            val m = metas.getJSONObject(i)
            result.add(
                MetaItem(
                    id = m.optString("id"),
                    type = m.optString("type", type),
                    name = m.optString("name", "Untitled"),
                    poster = m.optString("poster").takeIf { it.isNotBlank() },
                    description = m.optString("description", ""),
                    releaseInfo = m.optString("releaseInfo", "")
                )
            )
        }
        return result
    }

    suspend fun fetchMeta(type: String, id: String): MetaDetail? {
        val base = AddonStore.DEFAULT_CINEMETA.removeSuffix("/manifest.json")
        val encodedId = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
        val json = getJson("$base/meta/$type/$encodedId.json") ?: return null
        val m = json.optJSONObject("meta") ?: return null

        val item = MetaItem(
            id = m.optString("id", id),
            type = m.optString("type", type),
            name = m.optString("name", "Untitled"),
            poster = m.optString("poster").takeIf { it.isNotBlank() },
            description = m.optString("description", ""),
            releaseInfo = m.optString("releaseInfo", "")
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
                            episode = ep
                        )
                    )
                }
            }
        }
        return MetaDetail(item, episodes.sortedWith(compareBy({ it.season }, { it.episode })))
    }

    suspend fun fetchStreams(context: Context, type: String, videoId: String): List<StreamItem> =
        coroutineScope {
            val encodedId = URLEncoder.encode(videoId, "UTF-8").replace("+", "%20")
            val addons = AddonStore.getAddons(context)
                .filterNot { it.manifestUrl == AddonStore.DEFAULT_CINEMETA }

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

                            add(StreamItem(addon.name, label, directUrl, extUrl, headers))
                        }
                    }
                }
            }.awaitAll().flatten()
        }
}