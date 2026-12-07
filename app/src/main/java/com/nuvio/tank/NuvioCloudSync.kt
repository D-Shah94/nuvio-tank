package com.nuvio.tank

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class SyncResult(
    val success: Boolean,
    val summary: String
)

object NuvioCloudSync {
    private const val BASE_URL = "https://api.nuvio.tv"
    private const val API_KEY = "sb_publishable_1Clq8rlTVACkdcZuqr6_AD__xUUC_EN"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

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
                    val err = runCatching { JSONObject(text).optString("error_description", JSONObject(text).optString("msg", text)) }
                        .getOrDefault("HTTP ${resp.code}")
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

    fun syncAllSync(context: Context): SyncResult {
        var session = TankStorage.getAccountSession(context)
            ?: return SyncResult(false, "Not signed in to a Nuvio account.")

        // 1. Pull profiles (refresh token once if 401)
        var profilesResp = postRpc(session.accessToken, "sync_pull_profiles", null)
        if (profilesResp.first == 401) {
            session = refreshTokenIfNeeded(context, session) ?: return SyncResult(false, "Session expired — please sign in again.")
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

        // 2. Pull Addons for active profile (or profile 1 if shared)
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
                            hasSubtitles = true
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

        // 3. Pull Library
        var syncedLibrary = 0
        val libBody = JSONObject()
            .put("p_profile_id", activeProfile.profileIndex)
            .put("p_limit", 200)
            .put("p_offset", 0)
        val libResp = postRpc(session.accessToken, "sync_pull_library", libBody)
        if (libResp.first in 200..299 && libResp.second.startsWith("[")) {
            runCatching {
                val arr = JSONArray(libResp.second)
                val cloudLib = mutableListOf<LibraryEntry>()
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val cid = item.optString("content_id")
                    val ctype = item.optString("content_type", "movie")
                    val name = item.optString("name")
                    if (cid.isNotBlank() && name.isNotBlank()) {
                        cloudLib.add(
                            LibraryEntry(
                                id = cid,
                                type = ctype,
                                name = name,
                                poster = item.optString("poster").takeIf { it.startsWith("http") },
                                releaseInfo = item.optString("release_info", "")
                            )
                        )
                    }
                }
                if (cloudLib.isNotEmpty()) {
                    val mergedLib = (cloudLib + TankStorage.getLibrary(context)).distinctBy { it.id }
                    TankStorage.saveLibrary(context, mergedLib)
                    syncedLibrary = cloudLib.size
                }
            }
        }

        // 4. Pull Watch Progress
        var syncedProgress = 0
        val progBody = JSONObject().put("p_profile_id", activeProfile.profileIndex)
        val progResp = postRpc(session.accessToken, "sync_pull_watch_progress", progBody)
        if (progResp.first in 200..299 && progResp.second.startsWith("[")) {
            runCatching {
                val arr = JSONArray(progResp.second)
                for (i in 0 until arr.length().coerceAtMost(30)) {
                    val w = arr.getJSONObject(i)
                    val cid = w.optString("content_id")
                    val ctype = w.optString("content_type", "movie")
                    val name = w.optString("name", w.optString("title", ""))
                    if (cid.isBlank() || name.isBlank()) continue
                    val rawPos = w.optLong("position_ms", w.optLong("position", w.optLong("current_time", 0L)))
                    val rawDur = w.optLong("duration_ms", w.optLong("duration", 0L))
                    val posMs = if (rawDur in 1..20_000) rawPos * 1000L else rawPos
                    val durMs = if (rawDur in 1..20_000) rawDur * 1000L else rawDur
                    if (durMs > 0L) {
                        val season = w.optInt("season", 0)
                        val episode = w.optInt("episode", 0)
                        val vid = w.optString("video_id").ifBlank {
                            if (season > 0 && episode > 0) "$cid:$season:$episode" else cid
                        }
                        TankStorage.saveWatchProgress(
                            context,
                            WatchProgress(
                                contentId = cid,
                                type = ctype,
                                name = name,
                                poster = w.optString("poster").takeIf { it.startsWith("http") },
                                videoId = vid,
                                season = season,
                                episode = episode,
                                positionMs = posMs,
                                durationMs = durMs
                            )
                        )
                        syncedProgress++
                    }
                }
            }
        }

        return SyncResult(
            true,
            "Synced (${activeProfile.name}): $syncedAddons addons • $syncedLibrary library • $syncedProgress progress"
        )
    }

    suspend fun syncAll(context: Context): SyncResult = withContext(Dispatchers.IO) {
        syncAllSync(context)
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
