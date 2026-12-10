package com.nuvio.tank

import android.content.Context
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

data class SyncResult(
    val success: Boolean,
    val summary: String
)

data class NuvioQrLoginStart(
    val deviceCode: String,
    val userCode: String,
    val qrUrl: String,
    val verificationUri: String,
    val deviceNonce: String,
    val pollIntervalSec: Int = 3,
    val error: String? = null
)

sealed class NuvioQrPollResult {
    data class Pending(val nextIntervalSec: Int? = null) : NuvioQrPollResult()
    object Approved : NuvioQrPollResult()
    data class Terminal(val reason: String) : NuvioQrPollResult()
}

object NuvioCloudSync {
    private const val BASE_URL = "https://api.nuvio.tv"
    private const val API_KEY = "sb_publishable_1Clq8rlTVACkdcZuqr6_AD__xUUC_EN"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val hydrationRunning = AtomicBoolean(false)

    @Volatile
    private var collectionsProbeFailedThisSession = false

    fun signInSync(context: Context, email: String, password: String): SyncResult {
        val body = JSONObject()
            .put("email", email.trim())
            .put("password", password)
            .toString()
            .toRequestBody(JSON_MEDIA)

        val req = Request.Builder()
            .url("$BASE_URL/auth/v1/token?grant_type=password")
            .header("apikey", API_KEY)
            .header("Content-Type", "application/json")
            .post(body)
            .build()

        return runCatching {
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val err = runCatching {
                        JSONObject(text).optString("error_description", JSONObject(text).optString("msg", text))
                    }.getOrDefault("HTTP ${resp.code}")
                    return SyncResult(false, "Sign-in failed: $err")
                }
                val json = JSONObject(text)
                val access = json.getString("access_token")
                val refresh = json.optString("refresh_token", "")
                val userEmail = json.optJSONObject("user")?.optString("email", email.trim()) ?: email.trim()

                val initialSession = NuvioAccountSession(
                    email = userEmail,
                    accessToken = access,
                    refreshToken = refresh,
                    activeProfileIndex = 1
                )
                TankStorage.saveAccountSession(context, initialSession)
                syncAllSync(context)
            }
        }.getOrElse { e ->
            SyncResult(false, "Network error: ${e.message}")
        }
    }

    private fun refreshTokenIfNeeded(context: Context, session: NuvioAccountSession): NuvioAccountSession? {
        if (session.refreshToken.isBlank()) return session
        val body = JSONObject().put("refresh_token", session.refreshToken).toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder()
            .url("$BASE_URL/auth/v1/token?grant_type=refresh_token")
            .header("apikey", API_KEY)
            .header("Content-Type", "application/json")
            .post(body)
            .build()

        return runCatching {
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use session
                val json = JSONObject(resp.body?.string().orEmpty())
                val updated = session.copy(
                    accessToken = json.optString("access_token", session.accessToken),
                    refreshToken = json.optString("refresh_token", session.refreshToken)
                )
                TankStorage.saveAccountSession(context, updated)
                updated
            }
        }.getOrDefault(session)
    }

    fun syncAllSync(context: Context, forceCollectionsProbe: Boolean = false): SyncResult {
        var session = TankStorage.getAccountSession(context)
            ?: return SyncResult(false, "Not signed in to a Nuvio account.")

        // 1. Pull Profiles (refresh token once if 401)
        var profilesResp = postRpc(session.accessToken, "sync_pull_profiles", null)
        if (profilesResp.first == 401) {
            session = refreshTokenIfNeeded(context, session)
                ?: return SyncResult(false, "Session expired — please sign in again.")
            profilesResp = postRpc(session.accessToken, "sync_pull_profiles", null)
        }

        val profiles = mutableListOf<NuvioProfile>()
        if (profilesResp.first in 200..299 && profilesResp.second.startsWith("[")) {
            runCatching {
                val arr = JSONArray(profilesResp.second)
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    profiles.add(
                        NuvioProfile(
                            profileIndex = p.optInt("profile_index", i + 1),
                            name = p.optString("name", "Profile ${i + 1}"),
                            usesPrimaryAddons = p.optBoolean("uses_primary_addons", false)
                        )
                    )
                }
            }
        }
        val finalProfiles = profiles.ifEmpty { session.profiles }
        val activeProfile = finalProfiles.firstOrNull { it.profileIndex == session.activeProfileIndex }
            ?: finalProfiles.first()
        session = session.copy(activeProfileIndex = activeProfile.profileIndex, profiles = finalProfiles)
        TankStorage.saveAccountSession(context, session)

        // 2. Pull Addons for active profile
        val addonProfileId = if (activeProfile.usesPrimaryAddons) 1 else activeProfile.profileIndex
        var syncedAddons = 0
        val addonReq = Request.Builder()
            .url("$BASE_URL/rest/v1/addons?select=*&profile_id=eq.$addonProfileId&order=sort_order")
            .header("apikey", API_KEY)
            .header("Authorization", "Bearer ${session.accessToken}")
            .get()
            .build()

        runCatching {
            NetworkClient.httpClient.newCall(addonReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val arr = JSONArray(resp.body?.string().orEmpty())
                    val merged = mutableListOf(TankStorage.defaultCinemeta())
                    for (i in 0 until arr.length()) {
                        val a = arr.getJSONObject(i)
                        if (!a.optBoolean("enabled", true)) continue
                        val rawUrl = a.optString("url").trim()
                        if (!rawUrl.startsWith("http")) continue
                        val manifestUrl = if (rawUrl.endsWith("/manifest.json")) rawUrl
                        else "${rawUrl.removeSuffix("/")}/manifest.json"
                        if (manifestUrl == TankStorage.DEFAULT_CINEMETA) continue

                        val fetched = TankStorage.fetchManifestSync(manifestUrl) ?: AddonConfig(
                            manifestUrl = manifestUrl,
                            name = a.optString("name").ifBlank { "Nuvio Addon" },
                            hasStreams = true,
                            hasSubtitles = true,
                            addonId = a.optString("addon_id", "")
                        )
                        if (merged.none { it.manifestUrl.equals(fetched.manifestUrl, true) }) {
                            merged.add(fetched)
                            syncedAddons++
                        }
                    }
                    if (syncedAddons > 0) TankStorage.saveAddons(context, merged)
                }
            }
        }

        // 3. Pull ALL Library pages (loop p_offset until the final page is smaller than pageSize)
        var syncedLibrary = 0
        val titleLookup = HashMap<String, Pair<String, String?>>()
        TankStorage.getLibrary(context).forEach { titleLookup[it.id] = it.name to it.poster }

        val cloudLib = mutableListOf<LibraryEntry>()
        val pageSize = 500
        var offset = 0
        while (offset < 2500) {
            val libBody = JSONObject()
                .put("p_profile_id", activeProfile.profileIndex)
                .put("p_limit", pageSize)
                .put("p_offset", offset)
            val libResp = postRpc(session.accessToken, "sync_pull_library", libBody)
            if (libResp.first !in 200..299 || !libResp.second.trimStart().startsWith("[")) break

            var fetchedCount = 0
            runCatching {
                val arr = JSONArray(libResp.second)
                fetchedCount = arr.length()
                for (i in 0 until fetchedCount) {
                    val item = arr.getJSONObject(i)
                    val cid = item.optString("content_id")
                    val ctype = item.optString("content_type", "movie")
                    val name = item.optString("name")
                    val poster = item.optString("poster").takeIf { it.startsWith("http") }
                    if (cid.isNotBlank() && name.isNotBlank()) {
                        titleLookup[cid] = name to poster
                        cloudLib.add(
                            LibraryEntry(
                                id = cid,
                                type = ctype,
                                name = name,
                                poster = poster,
                                releaseInfo = item.optString("release_info", "")
                            )
                        )
                    }
                }
            }
            if (fetchedCount < pageSize) break
            offset += pageSize
        }
        if (cloudLib.isNotEmpty()) {
            val mergedLib = (cloudLib + TankStorage.getLibrary(context)).distinctBy { it.id }
            TankStorage.saveLibrary(context, mergedLib)
            syncedLibrary = cloudLib.size
        }

        // 4. Pull recent Watched Items (pages 1 & 2) to enrich Continue Watching titles
        for (histPage in 1..2) {
            val histBody = JSONObject()
                .put("p_profile_id", activeProfile.profileIndex)
                .put("p_page", histPage)
                .put("p_page_size", 150)
            val histResp = postRpc(session.accessToken, "sync_pull_watched_items", histBody)
            if (histResp.first !in 200..299 || !histResp.second.trimStart().startsWith("[")) break
            var count = 0
            runCatching {
                val arr = JSONArray(histResp.second)
                count = arr.length()
                for (i in 0 until count) {
                    val h = arr.getJSONObject(i)
                    val cid = h.optString("content_id")
                    val title = h.optString("title")
                        .replace(Regex("\\s+S\\d+E\\d+.*$", RegexOption.IGNORE_CASE), "")
                        .trim()
                    if (cid.isNotBlank() && title.isNotBlank() && !titleLookup.containsKey(cid)) {
                        titleLookup[cid] = title to null
                    }
                }
            }
            if (count < 150) break
        }

        // 5. Pull Watch Progress (up to 500 entries, with fallback to 100 if server rejects large limit)
        var syncedProgress = 0
        var progResp = postRpc(
            session.accessToken,
            "sync_pull_watch_progress",
            JSONObject()
                .put("p_profile_id", activeProfile.profileIndex)
                .put("p_limit", 500)
        )
        if (progResp.first !in 200..299) {
            progResp = postRpc(
                session.accessToken,
                "sync_pull_watch_progress",
                JSONObject()
                    .put("p_profile_id", activeProfile.profileIndex)
                    .put("p_limit", 100)
            )
        }
        if (progResp.first in 200..299 && progResp.second.trimStart().startsWith("[")) {
            runCatching {
                val arr = JSONArray(progResp.second)
                val rows = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) rows.add(arr.getJSONObject(i))
                rows.sortBy { it.optLong("last_watched", 0L) }

                for (w in rows) {
                    val cid = w.optString("content_id").trim()
                    val ctype = w.optString("content_type", "movie").trim()
                    if (cid.isBlank()) continue

                    val rawPos = w.optLong("position", 0L)
                    val rawDur = w.optLong("duration", 0L)
                    val posMs = if (rawDur in 1..25_000L) rawPos * 1000L else rawPos
                    val durMs = if (rawDur in 1..25_000L) rawDur * 1000L else rawDur
                    if (durMs <= 0L) continue

                    val season = if (w.isNull("season")) 0 else w.optInt("season", 0)
                    val episode = if (w.isNull("episode")) 0 else w.optInt("episode", 0)
                    val vid = w.optString("video_id").ifBlank {
                        if (season > 0 && episode > 0) "$cid:$season:$episode" else cid
                    }
                    val lastWatched = w.optLong("last_watched", System.currentTimeMillis())
                        .let { if (it in 1..9_999_999_999L) it * 1000L else it }

                    val known = titleLookup[cid]
                    val resolvedName = w.optString("name").ifBlank { known?.first ?: "" }
                    val resolvedPoster = w.optString("poster").takeIf { it.startsWith("http") } ?: known?.second

                    TankStorage.saveWatchProgress(
                        context = context,
                        progress = WatchProgress(
                            contentId = cid,
                            type = ctype,
                            name = resolvedName,
                            poster = resolvedPoster,
                            videoId = vid,
                            season = season,
                            episode = episode,
                            positionMs = posMs,
                            durationMs = durMs,
                            updatedAt = lastWatched
                        ),
                        preserveTimestamp = true
                    )
                    syncedProgress++
                }
            }
        }

        // 6. Best-effort Nuvio Cloud Collections Pull
        val syncedCollections = pullCollectionsSync(
            context,
            session.accessToken,
            activeProfile.profileIndex,
            forceProbe = forceCollectionsProbe
        )
        val colPart = if (syncedCollections > 0) " • $syncedCollections collections" else ""

        return SyncResult(
            true,
            "Synced (${activeProfile.name}): $syncedAddons addons • $syncedLibrary library • $syncedProgress progress$colPart"
        )
    }

    private fun pullCollectionsSync(
        context: Context,
        accessToken: String,
        profileId: Int,
        forceProbe: Boolean = false
    ): Int {
        if (!forceProbe && collectionsProbeFailedThisSession) return 0
        val candidates = listOf(
            { postRpc(accessToken, "sync_pull_collections", JSONObject().put("p_profile_id", profileId)) },
            { getRest(accessToken, "/rest/v1/collections?select=*&profile_id=eq.$profileId&order=sort_order") },
            { getRest(accessToken, "/rest/v1/user_collections?select=*&profile_id=eq.$profileId") }
        )

        var any2xx = false
        for (call in candidates) {
            val (code, body) = call()
            if (code in 200..299) any2xx = true
            if (code in 200..299 && body.trim().length > 2) {
                val parsed = TankStorage.parseCollectionsArray(body)
                if (parsed.isNotEmpty()) {
                    collectionsProbeFailedThisSession = false
                    val existingById = TankStorage.getCollections(context).associateBy { it.id }
                    val merged = parsed.map { incoming ->
                        val prev = existingById[incoming.id]
                        if (prev != null) incoming.copy(enabled = prev.enabled) else incoming
                    }
                    TankStorage.saveCollections(context, merged)
                    return merged.size
                }
            }
        }
        if (!any2xx) collectionsProbeFailedThisSession = true
        return 0
    }

    suspend fun syncAll(context: Context, forceCollectionsProbe: Boolean = true): SyncResult = withContext(Dispatchers.IO) {
        syncAllSync(context, forceCollectionsProbe = forceCollectionsProbe)
    }

    /**
     * Hydrates titles & posters for Continue Watching entries synced from Nuvio Cloud
     * in memory-safe batches of 8 (up to 40 active items) with single-flight protection
     * and atomic batch writes to prevent concurrent SharedPreferences clobbering.
     */
    suspend fun hydrateMissingProgressMeta(context: Context): Boolean {
        if (!hydrationRunning.compareAndSet(false, true)) return false
        return try {
            coroutineScope {
                val missing = TankStorage.getContinueWatching(context)
                    .filter { !it.isCompleted && (it.name.isBlank() || it.poster.isNullOrBlank()) }
                    .take(40)
                if (missing.isEmpty()) return@coroutineScope false

                var anyUpdated = false
                for (chunk in missing.chunked(8)) {
                    val fetched = chunk.map { item ->
                        async(Dispatchers.IO) {
                            val detail = AddonEngine.fetchMeta(context, item.type, item.contentId)
                            if (detail != null && (detail.meta.name.isNotBlank() || !detail.meta.poster.isNullOrBlank())) {
                                item.contentId to (detail.meta.name to detail.meta.poster)
                            } else null
                        }
                    }.awaitAll().filterNotNull().toMap()

                    if (fetched.isNotEmpty() && TankStorage.updateWatchProgressMetaBatch(context, fetched)) {
                        anyUpdated = true
                    }
                }
                anyUpdated
            }
        } finally {
            hydrationRunning.set(false)
        }
    }

    // --- Official v1.3 Non-Destructive Write RPCs ---

    fun pushWatchProgressAsync(context: Context, progress: WatchProgress) {
        val appCtx = context.applicationContext
        if (!TankStorage.getSettings(appCtx).cloudPushEnabled) return
        val session = TankStorage.getAccountSession(appCtx) ?: return
        if (progress.type != "movie" && progress.type != "series" && progress.type != "anime") return
        val cloudType = if (progress.type == "anime") {
            if (progress.season > 0 && progress.episode > 0) "series" else "movie"
        } else progress.type

        Thread({
            runCatching {
                val entry = JSONObject()
                    .put("content_id", progress.contentId)
                    .put("content_type", cloudType)
                    .put("video_id", progress.videoId)
                    .put("position", progress.positionMs)
                    .put("duration", progress.durationMs)
                    .put("last_watched", progress.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis())
                if (cloudType == "series" && progress.season > 0 && progress.episode > 0) {
                    entry.put("season", progress.season)
                    entry.put("episode", progress.episode)
                }

                val body = JSONObject()
                    .put("p_profile_id", session.activeProfileIndex)
                    .put("p_entries", JSONArray().put(entry))

                val res = postRpc(session.accessToken, "sync_push_watch_progress", body)
                if (res.first == 401) {
                    val refreshed = refreshTokenIfNeeded(appCtx, session) ?: return@runCatching
                    postRpc(refreshed.accessToken, "sync_push_watch_progress", body)
                }
            }
        }, "nuvio-push-progress").apply {
            isDaemon = true
            start()
        }
    }

    fun deleteWatchProgressAsync(context: Context, progressKey: String) {
        val appCtx = context.applicationContext
        if (!TankStorage.getSettings(appCtx).cloudPushEnabled) return
        val session = TankStorage.getAccountSession(appCtx) ?: return
        if (progressKey.isBlank()) return

        Thread({
            runCatching {
                val body = JSONObject()
                    .put("p_progress_key", progressKey)
                    .put("p_profile_id", session.activeProfileIndex)
                val res = postRpc(session.accessToken, "sync_delete_watch_progress", body)
                if (res.first == 401) {
                    val refreshed = refreshTokenIfNeeded(appCtx, session) ?: return@runCatching
                    postRpc(refreshed.accessToken, "sync_delete_watch_progress", body)
                }
            }
        }, "nuvio-del-progress").apply {
            isDaemon = true
            start()
        }
    }

    fun pushLibraryItemAsync(context: Context, entry: LibraryEntry, added: Boolean) {
        val appCtx = context.applicationContext
        if (!TankStorage.getSettings(appCtx).cloudPushEnabled) return
        val session = TankStorage.getAccountSession(appCtx) ?: return
        val clientId = TankStorage.getOriginClientId(appCtx)

        Thread({
            runCatching {
                val rpc = if (added) "sync_push_library_items" else "sync_delete_library_items"
                val body = if (added) {
                    val itemObj = JSONObject()
                        .put("content_id", entry.id)
                        .put("content_type", entry.type)
                        .put("name", entry.name)
                        .put("poster", entry.poster ?: "")
                        .put("poster_shape", "POSTER")
                        .put("release_info", entry.releaseInfo)
                        .put("added_at", System.currentTimeMillis())
                    JSONObject()
                        .put("p_profile_id", session.activeProfileIndex)
                        .put("p_origin_client_id", clientId)
                        .put("p_items", JSONArray().put(itemObj))
                } else {
                    val keyObj = JSONObject()
                        .put("content_id", entry.id)
                        .put("content_type", entry.type)
                    JSONObject()
                        .put("p_profile_id", session.activeProfileIndex)
                        .put("p_origin_client_id", clientId)
                        .put("p_keys", JSONArray().put(keyObj))
                }

                val res = postRpc(session.accessToken, rpc, body)
                if (res.first == 401) {
                    val refreshed = refreshTokenIfNeeded(appCtx, session) ?: return@runCatching
                    postRpc(refreshed.accessToken, rpc, body)
                }
            }
        }, "nuvio-push-library").apply {
            isDaemon = true
            start()
        }
    }

    // --- Official 1-Tap nuvio.tv QR Device Login ---

    private fun generateDeviceNonce(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    suspend fun startQrLogin(): NuvioQrLoginStart = withContext(Dispatchers.IO) {
        val nonce = generateDeviceNonce()
        val deviceName = Build.MODEL.orEmpty().ifBlank { "Fire TV Stick" }

        for (redirectBase in listOf("https://nuvio.tv/link", "https://nuvio.tv/device", "https://nuvio.tv/tv-login")) {
            val params = JSONObject()
                .put("p_device_nonce", nonce)
                .put("p_redirect_base_url", redirectBase)
                .put("p_device_type", "tv")
                .put("p_device_name", deviceName)
            val (code, body) = postAnonJson("/rest/v1/rpc/start_device_login_session", params)
            if (code in 200..299 && body.trimStart().startsWith("[")) {
                val parsed = parseDeviceStartArray(body, nonce, redirectBase)
                if (parsed != null) return@withContext parsed
            }
            val low = body.lowercase()
            if (low.contains("could not find the function") && low.contains("start_device_login_session")) {
                break
            }
            if (!low.contains("redirect")) {
                break
            }
        }

        val legacyRedirect = "https://nuvio.tv/tv-login"
        var legacyParams = JSONObject()
            .put("p_device_nonce", nonce)
            .put("p_redirect_base_url", legacyRedirect)
            .put("p_device_name", deviceName)
        var resp = postAnonJson("/rest/v1/rpc/start_tv_login_session", legacyParams)

        if (resp.first !in 200..299 && resp.second.lowercase().contains("p_device_name")) {
            legacyParams = JSONObject()
                .put("p_device_nonce", nonce)
                .put("p_redirect_base_url", legacyRedirect)
            resp = postAnonJson("/rest/v1/rpc/start_tv_login_session", legacyParams)
        }

        if (resp.first in 200..299 && resp.second.trimStart().startsWith("[")) {
            val parsed = parseDeviceStartArray(resp.second, nonce, legacyRedirect)
            if (parsed != null) return@withContext parsed
        }

        val errMsg = runCatching {
            val obj = JSONObject(resp.second)
            obj.optString("message", obj.optString("error", "HTTP ${resp.first}"))
        }.getOrDefault("HTTP ${resp.first}")
        NuvioQrLoginStart("", "", "", "", nonce, error = "Could not start QR login: $errMsg")
    }

    private fun parseDeviceStartArray(
        rawArray: String,
        nonce: String,
        fallbackUri: String
    ): NuvioQrLoginStart? = runCatching {
        val arr = JSONArray(rawArray)
        if (arr.length() == 0) return@runCatching null
        val o = arr.getJSONObject(0)
        val deviceCode = o.optString("device_code").ifBlank { o.optString("code") }
        val userCode = o.optString("user_code").ifBlank { deviceCode }
        val qrUrl = o.optString("verification_uri_complete")
            .ifBlank { o.optString("web_url") }
            .ifBlank { "$fallbackUri?code=$userCode" }
        val verifyUri = o.optString("verification_uri").ifBlank { fallbackUri }
        val interval = o.optInt("poll_interval_seconds", o.optInt("poll_interval", 3)).coerceAtLeast(2)
        if (deviceCode.isBlank()) return@runCatching null
        NuvioQrLoginStart(
            deviceCode = deviceCode,
            userCode = userCode,
            qrUrl = qrUrl,
            verificationUri = verifyUri,
            deviceNonce = nonce,
            pollIntervalSec = interval
        )
    }.getOrNull()

    suspend fun pollQrLogin(deviceCode: String, deviceNonce: String): NuvioQrPollResult =
        withContext(Dispatchers.IO) {
            val params = JSONObject()
                .put("p_code", deviceCode)
                .put("p_device_nonce", deviceNonce)
            val (code, body) = postAnonJson("/rest/v1/rpc/poll_tv_login_session", params)
            if (code !in 200..299 || !body.trimStart().startsWith("[")) {
                return@withContext NuvioQrPollResult.Terminal("Poll error (HTTP $code)")
            }
            runCatching {
                val arr = JSONArray(body)
                if (arr.length() == 0) return@runCatching NuvioQrPollResult.Pending()
                val o = arr.getJSONObject(0)
                val status = o.optString("status", "pending").lowercase()
                val interval = o.optInt("poll_interval_seconds", 0).takeIf { it >= 2 }
                when (status) {
                    "approved" -> NuvioQrPollResult.Approved
                    "expired" -> NuvioQrPollResult.Terminal("QR code expired — generate a new one.")
                    "used", "cancelled" -> NuvioQrPollResult.Terminal("QR session $status.")
                    else -> NuvioQrPollResult.Pending(interval)
                }
            }.getOrDefault(NuvioQrPollResult.Pending())
        }

    suspend fun exchangeQrLogin(
        context: Context,
        deviceCode: String,
        deviceNonce: String
    ): SyncResult = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("code", deviceCode)
            .put("device_nonce", deviceNonce)
        val (httpCode, body) = postAnonJson("/functions/v1/tv-logins-exchange", payload)
        if (httpCode !in 200..299) {
            val err = runCatching {
                val o = JSONObject(body)
                o.optString("error_description", o.optString("error", o.optString("message", "HTTP $httpCode")))
            }.getOrDefault("HTTP $httpCode")
            return@withContext SyncResult(false, "QR exchange failed: $err")
        }

        runCatching {
            val json = JSONObject(body)
            val access = json.getString("access_token")
            val refresh = json.optString("refresh_token", "")
            var email = json.optJSONObject("user")?.optString("email").orEmpty()
            if (email.isBlank()) {
                email = fetchCurrentUserEmailSync(access).ifBlank { "nuvio-user" }
            }
            TankStorage.saveAccountSession(
                context,
                NuvioAccountSession(
                    email = email,
                    accessToken = access,
                    refreshToken = refresh,
                    activeProfileIndex = 1
                )
            )
            syncAllSync(context)
        }.getOrElse { e ->
            SyncResult(false, "Sign-in parse error: ${e.message}")
        }
    }

    private fun fetchCurrentUserEmailSync(accessToken: String): String = runCatching {
        val req = Request.Builder()
            .url("$BASE_URL/auth/v1/user")
            .header("apikey", API_KEY)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .get()
            .build()
        NetworkClient.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use ""
            JSONObject(resp.body?.string().orEmpty()).optString("email", "")
        }
    }.getOrDefault("")

    private fun postAnonJson(endpoint: String, bodyObj: JSONObject): Pair<Int, String> {
        return runCatching {
            val req = Request.Builder()
                .url("$BASE_URL$endpoint")
                .header("apikey", API_KEY)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .post(bodyObj.toString().toRequestBody(JSON_MEDIA))
                .build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        }.getOrDefault(0 to "")
    }

    private fun getRest(accessToken: String, endpoint: String): Pair<Int, String> {
        return runCatching {
            val req = Request.Builder()
                .url("$BASE_URL$endpoint")
                .header("apikey", API_KEY)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .get()
                .build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        }.getOrDefault(0 to "")
    }

    private fun postRpc(accessToken: String, rpcName: String, bodyObj: JSONObject?): Pair<Int, String> {
        return runCatching {
            val body = (bodyObj?.toString() ?: "{}").toRequestBody(JSON_MEDIA)
            val req = Request.Builder()
                .url("$BASE_URL/rest/v1/rpc/$rpcName")
                .header("apikey", API_KEY)
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/json")
                .post(body)
                .build()
            NetworkClient.httpClient.newCall(req).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        }.getOrDefault(0 to "")
    }
}
