package com.nuvio.tank

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

data class LiveChannel(
    val name: String,
    val group: String,
    val url: String,
    val logo: String? = null
)

object LiveTvEngine {
    private var cachedUrl: String = ""
    private var cachedChannels: List<LiveChannel> = emptyList()

    fun clearCache() {
        cachedUrl = ""
        cachedChannels = emptyList()
    }

    suspend fun loadChannels(context: Context, forceRefresh: Boolean = false): List<LiveChannel> =
        withContext(Dispatchers.IO) {
            val url = TankStorage.getM3uUrl(context)
            if (url.isBlank()) return@withContext emptyList()
            if (!forceRefresh && url == cachedUrl && cachedChannels.isNotEmpty()) {
                return@withContext cachedChannels
            }

            val parsed = mutableListOf<LiveChannel>()
            runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "NuvioTank/0.3").build()
                NetworkClient.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val reader = resp.body?.charStream()?.buffered() ?: return@use
                    val groupRegex = Regex("""group-title="([^"]*)"""")
                    val logoRegex = Regex("""tvg-logo="([^"]*)"""")

                    var pendingName = ""
                    var pendingGroup = "General"
                    var pendingLogo: String? = null

                    var line = reader.readLine()
                    while (line != null && parsed.size < 2500) {
                        val trimmed = line.trim()
                        when {
                            trimmed.startsWith("#EXTINF:", ignoreCase = true) -> {
                                pendingGroup = groupRegex.find(trimmed)?.groupValues?.get(1)?.ifBlank { "General" } ?: "General"
                                pendingLogo = logoRegex.find(trimmed)?.groupValues?.get(1)?.takeIf { it.startsWith("http") }
                                pendingName = trimmed.substringAfterLast(",", "").trim().ifBlank { "Channel ${parsed.size + 1}" }
                            }
                            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> {
                                if (pendingName.isNotBlank()) {
                                    parsed.add(LiveChannel(pendingName, pendingGroup, trimmed, pendingLogo))
                                }
                                pendingName = ""
                            }
                        }
                        line = reader.readLine()
                    }
                }
            }

            if (parsed.isNotEmpty()) {
                cachedUrl = url
                cachedChannels = parsed
            }
            parsed
        }
}
