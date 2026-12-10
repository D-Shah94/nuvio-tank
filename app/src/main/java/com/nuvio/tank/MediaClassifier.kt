package com.nuvio.tank

import androidx.media3.common.PlaybackException

enum class AnimeAudioMode(val key: String, val label: String) {
    JAPANESE_ORIGINAL("ja", "Japanese / Original"),
    ENGLISH_DUB("en", "English Dub"),
    ASK("ask", "Ask When Multiple Tracks");

    companion object {
        fun fromKey(key: String?): AnimeAudioMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: JAPANESE_ORIGINAL
    }
}

object MediaClassifier {

    private val animeIdPrefixes = listOf("kitsu:", "mal:", "anilist:", "anidb:")
    private val japaneseScriptRegex = Regex("[\\u3040-\\u30FF\\u4E00-\\u9FFF]")
    private val japaneseLangRegex = Regex("\\b(ja|jp|jpn|japanese)\\b", RegexOption.IGNORE_CASE)
    private val japanCountryRegex = Regex("\\b(japan|jp|jpn)\\b", RegexOption.IGNORE_CASE)
    private val uhdRegex = Regex(
        "\\b(4K|8K|UHD|FUHD|2160P|4320P|HDR10\\+?|HDR|DOLBY\\s*VISION|HEVC\\s*10|H\\.?265\\s*10)\\b",
        RegexOption.IGNORE_CASE
    )

    val LIVE_QUALITY_FILTER_OPTIONS: List<Pair<String, String>> = listOf(
        "4K" to "4K / 2160p",
        "8K" to "8K / 4320p (Opt-in — some providers label 1080p as 8K)",
        "UHD" to "UHD / FUHD",
        "HDR" to "HDR / HDR10 / Dolby Vision",
        "HEVC10" to "HEVC 10-bit / H.265 10-bit",
        "RAW" to "RAW / High-Bitrate Uncompressed"
    )

    private val LIVE_TAG_REGEXES: Map<String, Regex> = mapOf(
        "4K" to Regex("\\b(4K|2160P)\\b", RegexOption.IGNORE_CASE),
        "8K" to Regex("\\b(8K|4320P)\\b", RegexOption.IGNORE_CASE),
        "UHD" to Regex("\\b(UHD|FUHD)\\b", RegexOption.IGNORE_CASE),
        "HDR" to Regex("\\b(HDR10\\+?|HDR|DOLBY\\s*VISION|DOVI)\\b", RegexOption.IGNORE_CASE),
        "HEVC10" to Regex("\\b(HEVC\\s*10|H\\.?265\\s*10|10-?BIT)\\b", RegexOption.IGNORE_CASE),
        "RAW" to Regex("\\b(RAW)\\b", RegexOption.IGNORE_CASE)
    )

    /**
     * Returns true for episodic content types ("series" and "anime") or any title with parsed episodes.
     */
    fun isSeriesLike(type: String?, hasEpisodes: Boolean = false): Boolean {
        if (hasEpisodes) return true
        return type.equals("series", ignoreCase = true) || type.equals("anime", ignoreCase = true)
    }

    /**
     * Detects both anime movies and anime series using ID prefixes (AIOMetadata/Kitsu/MAL),
     * genre tags, and Japanese origin signals (including multi-value Cinemeta fields like "Japanese, English").
     */
    fun isAnime(
        itemId: String?,
        genres: List<String> = emptyList(),
        originalLanguage: String? = null,
        country: String? = null,
        title: String? = null,
        type: String? = null
    ): Boolean {
        if (type.equals("anime", ignoreCase = true)) return true
        val idLower = itemId?.lowercase().orEmpty()
        if (animeIdPrefixes.any { idLower.startsWith(it) }) return true

        val lowerGenres = genres.map { it.lowercase().trim() }
        if (lowerGenres.any { it == "anime" }) return true
        if (lowerGenres.none { it == "animation" }) return false

        val lang = originalLanguage?.trim().orEmpty()
        val ctry = country?.trim().orEmpty()
        return (lang.isNotBlank() && japaneseLangRegex.containsMatchIn(lang)) ||
            (ctry.isNotBlank() && japanCountryRegex.containsMatchIn(ctry)) ||
            (title != null && japaneseScriptRegex.containsMatchIn(title))
    }

    fun isAnime(meta: MetaItem): Boolean = isAnime(
        itemId = meta.id,
        genres = meta.genres,
        originalLanguage = meta.originalLanguage,
        country = meta.country,
        title = meta.name,
        type = meta.type
    )

    /**
     * Returns the effective preferred language code ("en", "ja", "auto", etc.)
     * or null when AnimeAudioMode.ASK should prompt the user on multi-audio titles.
     */
    fun effectiveAudioLang(
        isAnimeTitle: Boolean,
        settings: TankSettings
    ): String? {
        if (!isAnimeTitle) return settings.preferredAudioLang
        return when (AnimeAudioMode.fromKey(settings.preferredAnimeAudioLang)) {
            AnimeAudioMode.JAPANESE_ORIGINAL -> "ja"
            AnimeAudioMode.ENGLISH_DUB -> "en"
            AnimeAudioMode.ASK -> null
        }
    }

    /** Detects 4K / UHD / 10-bit Live TV channels unsupported by Fire TV Stick 2nd Gen (MT8127D). */
    fun isLikely4kLiveChannel(channelName: String, groupTitle: String? = null, url: String = ""): Boolean {
        return uhdRegex.containsMatchIn(channelName) ||
            (groupTitle != null && uhdRegex.containsMatchIn(groupTitle)) ||
            uhdRegex.containsMatchIn(url)
    }

    /** Granular tag filter so users can pick exactly which tags (4K, 8K, UHD, HDR, HEVC10, RAW) to hide. */
    fun matchesHiddenLiveQualityTags(
        channelName: String,
        groupTitle: String? = null,
        url: String = "",
        hiddenTags: Set<String>
    ): Boolean {
        if (hiddenTags.isEmpty()) return false
        for (tag in hiddenTags) {
            val rx = LIVE_TAG_REGEXES[tag.uppercase()] ?: continue
            if (rx.containsMatchIn(channelName) ||
                (groupTitle != null && rx.containsMatchIn(groupTitle)) ||
                rx.containsMatchIn(url)
            ) {
                return true
            }
        }
        return false
    }

    /** Translates Media3 hardware decoder init failures into actionable Fire TV Stick guidance. */
    fun friendlyPlaybackError(error: PlaybackException, is4kLikely: Boolean): String {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED -> {
                if (is4kLikely) {
                    "4K / 10-bit stream is unsupported on Fire TV Stick 2nd Gen hardware. Pick a 1080p/FHD channel or enable 'Hide 4K Channels' in Settings → Live TV."
                } else {
                    "Hardware decoder failed to initialize (likely 4K or 10-bit HEVC). Try a 1080p H.264 stream from the menu."
                }
            }
            else -> "Playback error (${error.errorCodeName}). Choose another stream from the menu."
        }
    }
}
