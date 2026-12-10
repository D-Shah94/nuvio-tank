package com.nuvio.tank

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class CollectionFetchResult(
    val items: List<MetaItem>,
    val missingTmdbKey: Boolean = false,
    val missingTraktKey: Boolean = false
)

/**
 * Resolves Desktop Nuvio / Kaptain collection folder sources across all three providers:
 * - "addon" (Stremio / AIOMetadata / Bingecat catalogs with smart genre fallback)
 * - "tmdb" (DISCOVER, LIST, COMPANY, COLLECTION via TMDB v3/v4 API)
 * - "trakt" (public Trakt lists via traktListId)
 */
object CollectionEngine {

    private fun shortClient() = NetworkClient.httpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    suspend fun fetchSources(
        context: Context,
        sources: List<NuvioCollectionSource>,
        hideUnreleased: Boolean = false,
        maxSources: Int = 6
    ): CollectionFetchResult = coroutineScope {
        val target = sources.take(maxSources)
        val tmdbKey = TankStorage.getTmdbApiKey(context)
        val traktClientId = TankStorage.getTraktClientId(context)
        val addons = TankStorage.getAddons(context)

        val missingTmdb = AtomicBoolean(false)
        val missingTrakt = AtomicBoolean(false)

        val batches = target.map { src ->
            async(Dispatchers.IO) {
                when (src.provider.lowercase()) {
                    "tmdb" -> {
                        if (tmdbKey.isBlank()) {
                            missingTmdb.set(true)
                            emptyList()
                        } else {
                            fetchTmdbSource(src, tmdbKey)
                        }
                    }
                    "trakt" -> {
                        if (traktClientId.isBlank()) {
                            missingTrakt.set(true)
                            emptyList()
                        } else {
                            fetchTraktSource(src, traktClientId)
                        }
                    }
                    else -> fetchAddonSource(src, addons)
                }
            }
        }.awaitAll()

        val combined = batches.flatten()
            .distinctBy { it.id }
            .let { list ->
                if (hideUnreleased) list.filterNot { AddonEngine.isLikelyUnreleased(it.releaseInfo) }
                else list
            }

        CollectionFetchResult(
            items = combined,
            missingTmdbKey = missingTmdb.get(),
            missingTraktKey = missingTrakt.get()
        )
    }

    private suspend fun fetchAddonSource(
        src: NuvioCollectionSource,
        addons: List<AddonConfig>
    ): List<MetaItem> {
        val matchedAddon = resolveAddon(src, addons)
        val baseUrl = matchedAddon?.baseUrl
            ?: TankStorage.DEFAULT_CINEMETA.removeSuffix("/manifest.json")

        // In Kaptain exports, addon source "genre" is often a UI display label (e.g. "Trakt: Up Next")
        // rather than a Stremio manifest genre parameter. Only pass genre if manifest supports it,
        // and fall back cleanly to no-genre if the genre-filtered call returns empty.
        val rawGenre = src.genre?.trim()?.takeIf { it.isNotBlank() && !it.equals("All", true) }
        val manifestCat = matchedAddon?.catalogs?.firstOrNull {
            it.id.equals(src.catalogId, ignoreCase = true) && it.type.equals(src.type, ignoreCase = true)
        } ?: matchedAddon?.catalogs?.firstOrNull {
            it.id.equals(src.catalogId, ignoreCase = true)
        }

        val shouldTryGenre = rawGenre != null && (
            manifestCat == null ||
                manifestCat.genres.isEmpty() ||
                manifestCat.genres.any { it.equals(rawGenre, ignoreCase = true) }
            )

        if (shouldTryGenre) {
            val withGenre = AddonEngine.fetchCatalog(
                type = src.type,
                catalogId = src.catalogId,
                baseUrl = baseUrl,
                genre = rawGenre,
                timeoutSec = 10L
            )
            if (withGenre.isNotEmpty()) return withGenre
        }

        return AddonEngine.fetchCatalog(
            type = src.type,
            catalogId = src.catalogId,
            baseUrl = baseUrl,
            genre = null,
            timeoutSec = 10L
        )
    }

    private fun resolveAddon(src: NuvioCollectionSource, addons: List<AddonConfig>): AddonConfig? {
        if (src.addonId.contains("cinemeta", ignoreCase = true)) {
            return addons.firstOrNull { it.manifestUrl == TankStorage.DEFAULT_CINEMETA }
        }
        if (src.addonId.isNotBlank()) {
            addons.firstOrNull {
                it.addonId.equals(src.addonId, ignoreCase = true) ||
                    it.name.equals(src.addonId, ignoreCase = true)
            }?.let { return it }

            // Partial ID match (e.g. "aio-metadata" vs "com.aiometadata...")
            val normTarget = src.addonId.lowercase().replace(Regex("[^a-z0-9]"), "")
            addons.firstOrNull { a ->
                val normId = a.addonId.lowercase().replace(Regex("[^a-z0-9]"), "")
                val normName = a.name.lowercase().replace(Regex("[^a-z0-9]"), "")
                normTarget.length >= 4 && (normId.contains(normTarget) || normName.contains(normTarget))
            }?.let { return it }
        }

        return addons.firstOrNull { addon ->
            addon.catalogs.any {
                it.id.equals(src.catalogId, ignoreCase = true) && it.type.equals(src.type, ignoreCase = true)
            }
        } ?: addons.firstOrNull { addon ->
            addon.catalogs.any { it.id.equals(src.catalogId, ignoreCase = true) }
        }
    }

    private suspend fun fetchTmdbSource(
        src: NuvioCollectionSource,
        apiKey: String
    ): List<MetaItem> = withContext(Dispatchers.IO) {
        val isTv = src.mediaType.equals("TV", true) || src.type.equals("series", true)
        val tmdbMedia = if (isTv) "tv" else "movie"
        val defaultType = if (isTv) "series" else "movie"
        val sourceType = src.tmdbSourceType.uppercase().ifBlank { "DISCOVER" }

        val urlBuilder = when (sourceType) {
            "COLLECTION" -> {
                if (src.tmdbId <= 0L) return@withContext emptyList()
                "https://api.themoviedb.org/3/collection/${src.tmdbId}".toHttpUrl().newBuilder()
            }
            "LIST" -> {
                if (src.tmdbId <= 0L) return@withContext emptyList()
                "https://api.themoviedb.org/3/list/${src.tmdbId}".toHttpUrl().newBuilder()
            }
            "COMPANY" -> {
                "https://api.themoviedb.org/3/discover/$tmdbMedia".toHttpUrl().newBuilder().apply {
                    if (src.tmdbId > 0L) addQueryParameter("with_companies", src.tmdbId.toString())
                }
            }
            else -> {
                "https://api.themoviedb.org/3/discover/$tmdbMedia".toHttpUrl().newBuilder()
            }
        }

        urlBuilder.addQueryParameter("language", "en-US")

        if (sourceType == "DISCOVER" || sourceType == "COMPANY") {
            val sortBy = src.sortBy.trim()
            if (sortBy.isNotBlank() && !sortBy.equals("original", ignoreCase = true)) {
                urlBuilder.addQueryParameter("sort_by", sortBy)
            }
            src.filters.forEach { (k, v) ->
                if (v.isBlank()) return@forEach
                val paramName = when (k) {
                    "withGenres" -> "with_genres"
                    "withoutGenres" -> "without_genres"
                    "withKeywords" -> "with_keywords"
                    "withoutKeywords" -> "without_keywords"
                    "withNetworks" -> "with_networks"
                    "withCompanies" -> "with_companies"
                    "withoutCompanies" -> "without_companies"
                    "withOriginCountry" -> "with_origin_country"
                    "withOriginalLanguage" -> "with_original_language"
                    "withWatchProviders" -> "with_watch_providers"
                    "withoutWatchProviders" -> "without_watch_providers"
                    "watchRegion" -> "watch_region"
                    "voteCountGte" -> "vote_count.gte"
                    "voteAverageGte" -> "vote_average.gte"
                    "voteAverageLte" -> "vote_average.lte"
                    "year" -> if (isTv) "first_air_date_year" else "primary_release_year"
                    "releaseDateGte" -> if (isTv) "first_air_date.gte" else "primary_release_date.gte"
                    "releaseDateLte" -> if (isTv) "first_air_date.lte" else "primary_release_date.lte"
                    else -> null
                }
                if (paramName != null) {
                    // Avoid duplicate with_companies if COMPANY already added it
                    if (!(sourceType == "COMPANY" && paramName == "with_companies" && src.tmdbId > 0L)) {
                        urlBuilder.addQueryParameter(paramName, v)
                    }
                }
            }
            if (src.filters.containsKey("withWatchProviders") && !src.filters.containsKey("watchRegion")) {
                urlBuilder.addQueryParameter("watch_region", "US")
            }
        }

        val isBearer = apiKey.length > 50 || apiKey.startsWith("eyJ")
        if (!isBearer) {
            urlBuilder.addQueryParameter("api_key", apiKey)
        }

        val reqBuilder = Request.Builder()
            .url(urlBuilder.build())
            .header("Accept", "application/json")
            .header("User-Agent", "NuvioTank/0.8")
        if (isBearer) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        runCatching {
            shortClient().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val raw = resp.body?.string().orEmpty()
                if (!raw.trimStart().startsWith("{")) return@use emptyList()
                val json = JSONObject(raw)
                val arr: JSONArray = when (sourceType) {
                    "COLLECTION" -> json.optJSONArray("parts")
                    "LIST" -> json.optJSONArray("items")
                    else -> json.optJSONArray("results")
                } ?: return@use emptyList()

                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val idNum = o.optLong("id", 0L)
                        if (idNum <= 0L) continue
                        val title = o.optString("title").ifBlank { o.optString("name", "") }.trim()
                        if (title.isBlank()) continue
                        val mType = when (o.optString("media_type").lowercase()) {
                            "tv" -> "series"
                            "movie" -> "movie"
                            else -> defaultType
                        }
                        val posterPath = o.optString("poster_path", "").takeIf { it.startsWith("/") }
                        val bgPath = o.optString("backdrop_path", "").takeIf { it.startsWith("/") }
                        val rel = o.optString("release_date").ifBlank { o.optString("first_air_date", "") }
                        val rating = o.optDouble("vote_average", 0.0)
                            .takeIf { it > 0.0 }
                            ?.let { String.format(Locale.US, "%.1f", it) }
                            .orEmpty()

                        add(
                            MetaItem(
                                id = "tmdb:$idNum",
                                type = mType,
                                name = title,
                                poster = posterPath?.let { "https://image.tmdb.org/t/p/w342$it" },
                                background = bgPath?.let { "https://image.tmdb.org/t/p/w780$it" },
                                description = o.optString("overview", ""),
                                releaseInfo = rel,
                                imdbRating = rating,
                                originalLanguage = o.optString("original_language", "")
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun fetchTraktSource(
        src: NuvioCollectionSource,
        clientId: String
    ): List<MetaItem> = withContext(Dispatchers.IO) {
        if (src.traktListId <= 0L) return@withContext emptyList()
        val isTv = src.mediaType.equals("TV", true) || src.type.equals("series", true)
        val kind = if (isTv) "shows" else "movies"
        val itemType = if (isTv) "series" else "movie"
        val url = "https://api.trakt.tv/lists/${src.traktListId}/items/$kind?limit=40"

        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("trakt-api-version", "2")
            .header("trakt-api-key", clientId)
            .header("User-Agent", "NuvioTank/0.8")
            .build()

        runCatching {
            shortClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val raw = resp.body?.string().orEmpty().trim()
                if (!raw.startsWith("[")) return@use emptyList()
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONObject(i) ?: continue
                        val media = row.optJSONObject(if (isTv) "show" else "movie")
                            ?: row.optJSONObject("movie")
                            ?: row.optJSONObject("show")
                            ?: continue
                        val ids = media.optJSONObject("ids") ?: continue
                        val imdb = ids.optString("imdb", "").takeIf { it.startsWith("tt", true) }
                        val tmdb = ids.optLong("tmdb", 0L)
                        val contentId = imdb ?: if (tmdb > 0L) "tmdb:$tmdb" else continue
                        val title = media.optString("title", "").trim()
                        if (title.isBlank()) continue
                        val year = media.optInt("year", 0).takeIf { it > 0 }?.toString().orEmpty()
                        add(
                            MetaItem(
                                id = contentId,
                                type = itemType,
                                name = title,
                                poster = imdb?.let { "https://images.metahub.space/poster/small/$it/img" },
                                releaseInfo = year,
                                imdbId = imdb
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }
}
