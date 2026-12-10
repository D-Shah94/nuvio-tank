package com.nuvio.tank

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import java.io.IOException

data class YouTubeVideoItem(
    val videoId: String,
    val url: String,
    val title: String,
    val channelName: String,
    val thumbnailUrl: String?,
    val durationSec: Long,
    val metaLine: String,
    val isLive: Boolean
)

data class YouTubeResolvedPlayback(
    val title: String,
    val videoId: String,
    val channelName: String = "",
    val thumbnailUrl: String? = null,
    val durationSec: Long = 0L,
    val streams: List<StreamItem>,
    val subtitles: List<ExternalSubtitle>,
    val relatedVideos: List<YouTubeVideoItem> = emptyList(),
    val isLive: Boolean,
    val error: String? = null
)

data class InstalledYouTubeApp(
    val label: String,
    val packageName: String,
    val launchIntent: Intent
)

object SmartTubeHelper {
    private val KNOWN_CLIENTS = listOf(
        "SmartTube" to "org.smarttube.stable",
        "SmartTube Beta" to "org.smarttube.beta",
        "SmartTube F-Droid" to "org.smarttube.fdroid",
        "SmartTube (Legacy)" to "com.teamsmart.videomanager.tv",
        "SmartTube (Legacy)" to "com.liskovsoft.smarttubetv",
        "SmartTube Beta (Legacy)" to "com.liskovsoft.smarttubetv.beta",
        "YouTube for Fire TV" to "com.amazon.firetv.youtube",
        "YouTube TV" to "com.google.android.youtube.tv"
    )

    fun findInstalledClients(context: Context): List<InstalledYouTubeApp> {
        val pm = context.packageManager
        val found = LinkedHashMap<String, InstalledYouTubeApp>()

        for ((label, pkg) in KNOWN_CLIENTS) {
            val intent = pm.getLeanbackLaunchIntentForPackage(pkg)
                ?: pm.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                found[pkg] = InstalledYouTubeApp(label, pkg, intent)
            }
        }

        runCatching {
            val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
            val activities = pm.queryIntentActivities(probe, 0)
            for (ri in activities) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == context.packageName || found.containsKey(pkg)) continue
                val lowPkg = pkg.lowercase()
                if (lowPkg.contains("smarttube") || lowPkg.contains("youtube") || lowPkg.contains("newpipe")) {
                    val launch = pm.getLeanbackLaunchIntentForPackage(pkg)
                        ?: pm.getLaunchIntentForPackage(pkg)
                        ?: continue
                    val appLabel = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
                    found[pkg] = InstalledYouTubeApp(appLabel, pkg, launch)
                }
            }
        }

        return found.values.toList()
    }

    fun findPreferredSmartTube(context: Context): InstalledYouTubeApp? {
        val all = findInstalledClients(context)
        return all.firstOrNull { it.packageName.contains("smarttube", true) || it.packageName.contains("teamsmart", true) }
            ?: all.firstOrNull()
    }

    fun openVideoInClient(context: Context, videoId: String, pkgName: String? = null): Boolean {
        val targetPkg = pkgName ?: findPreferredSmartTube(context)?.packageName ?: return false
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)).apply {
                setPackage(targetPkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}

object YouTubeEngine {
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

    @Volatile
    private var initialized = false

    @Synchronized
    private fun ensureInit() {
        if (initialized) return
        NewPipe.init(
            TankNewPipeDownloader(),
            Localization("en", "GB"),
            ContentCountry("GB")
        )
        initialized = true
    }

    fun isYouTubeUrl(url: String): Boolean {
        val low = url.trim().lowercase()
        return low.contains("youtube.com/") || low.contains("youtu.be/")
    }

    fun extractVideoId(urlOrId: String): String {
        val trimmed = urlOrId.trim()
        if (Regex("^[a-zA-Z0-9_-]{11}$").matches(trimmed)) return trimmed
        val match = Regex("(?:v=|youtu\\.be/|/shorts/|/embed/|/live/)([a-zA-Z0-9_-]{11})").find(trimmed)
        return match?.groupValues?.get(1) ?: trimmed
    }

    private fun toVideoItem(item: StreamInfoItem): YouTubeVideoItem? {
        val url = item.url ?: return null
        val vid = extractVideoId(url)
        val thumb = item.thumbnails.maxByOrNull { it.width }?.url
            ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
        val isLive = item.streamType == StreamType.LIVE_STREAM || item.duration < 0
        val views = formatCompactViews(item.viewCount)
        val date = item.textualUploadDate.orEmpty()
        val meta = listOf(views, date).filter { it.isNotBlank() }.joinToString(" • ")

        return YouTubeVideoItem(
            videoId = vid,
            url = url,
            title = item.name.orEmpty().ifBlank { "Untitled Video" },
            channelName = item.uploaderName.orEmpty(),
            thumbnailUrl = thumb,
            durationSec = item.duration,
            metaLine = meta,
            isLive = isLive
        )
    }

    private fun normalizeYouTubeCaptionUrlToVtt(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.contains("fmt=vtt", ignoreCase = true)) return trimmed
        return if (Regex("([?&])fmt=[^&]+", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) {
            trimmed.replace(Regex("([?&])fmt=[^&]+", RegexOption.IGNORE_CASE), "$1fmt=vtt")
        } else {
            val sep = if (trimmed.contains("?")) "&" else "?"
            "${trimmed}${sep}fmt=vtt"
        }
    }

    suspend fun fetchCategoryOrSearch(query: String?): Pair<List<YouTubeVideoItem>, String?> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensureInit()
                val yt = ServiceList.YouTube
                val rawItems = if (query.isNullOrBlank() || query.equals("Trending", ignoreCase = true)) {
                    runCatching {
                        val kiosk = yt.kioskList.defaultKioskExtractor
                        kiosk.fetchPage()
                        KioskInfo.getInfo(kiosk).relatedItems
                    }.getOrElse {
                        val qh = yt.searchQHFactory.fromQuery("trending videos today", listOf("videos"), "")
                        SearchInfo.getInfo(yt, qh).relatedItems
                    }
                } else {
                    val qh = yt.searchQHFactory.fromQuery(query.trim(), listOf("videos"), "")
                    SearchInfo.getInfo(yt, qh).relatedItems
                }

                val mapped = rawItems
                    .filterIsInstance<StreamInfoItem>()
                    .mapNotNull { toVideoItem(it) }
                mapped to null
            }.getOrElse { e ->
                emptyList<YouTubeVideoItem>() to (e.message ?: e.javaClass.simpleName)
            }
        }

    suspend fun resolvePlayback(
        context: Context,
        videoIdOrUrl: String
    ): YouTubeResolvedPlayback = withContext(Dispatchers.IO) {
        val vid = extractVideoId(videoIdOrUrl)
        val watchUrl = "https://www.youtube.com/watch?v=$vid"

        runCatching {
            ensureInit()
            val settings = TankStorage.getSettings(context)
            val (info, deArrowTitle) = coroutineScope {
                val infoJob = async(Dispatchers.IO) { StreamInfo.getInfo(ServiceList.YouTube, watchUrl) }
                val titleJob = async(Dispatchers.IO) {
                    if (settings.enableDeArrow) IntroSkipEngine.fetchDeArrowTitle(vid) else null
                }
                infoJob.await() to titleJob.await()
            }
            val title = deArrowTitle?.takeIf { it.isNotBlank() }
                ?: info.name.orEmpty().ifBlank { "YouTube Video" }
            val channelName = info.uploaderName.orEmpty()
            val thumb = info.thumbnails.maxByOrNull { it.width }?.url
                ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
            val isLive = info.streamType == StreamType.LIVE_STREAM
            val resultStreams = mutableListOf<StreamItem>()

            // 1. Live HLS stream
            val hlsUrl = info.hlsUrl
            if (isLive && !hlsUrl.isNullOrBlank()) {
                resultStreams.add(
                    StreamItem(
                        addonName = "YouTube",
                        title = "LIVE HLS • $title",
                        url = hlsUrl,
                        externalUrl = watchUrl,
                        headers = mapOf("User-Agent" to USER_AGENT),
                        resolution = "LIVE",
                        codec = "HLS",
                        tankFriendly = true,
                        isYouTube = true,
                        ytId = vid
                    )
                )
            }

            // 2. Best non-AD audio track (prefer M4A/AAC matching user's language)
            val bestAudio = pickBestAudio(info.audioStreams, settings.preferredAudioLang, settings.skipAudioDescription)

            // 3. Hardware-friendly H.264 (avc1) video-only streams merged with bestAudio
            // MT8127D priority: 1080p <=30fps -> 720p (<=60fps) -> 1080p60 -> lower resolutions
            if (bestAudio != null && bestAudio.isUrl && bestAudio.content.startsWith("http")) {
                val h264Adaptive = info.videoOnlyStreams
                    .filter { v ->
                        v.isUrl && v.content.startsWith("http") &&
                            v.height in 360..1080 &&
                            (v.codec.orEmpty().contains("avc", true) || v.format?.suffix.equals("mp4", true))
                    }
                    .sortedWith(
                        compareByDescending<org.schabi.newpipe.extractor.stream.VideoStream> {
                            it.codec.orEmpty().contains("avc", true)
                        }.thenBy { v ->
                            when {
                                v.height >= 1000 && v.fps <= 30 -> 0 // Best: 1080p30
                                v.height in 700..999 && v.fps <= 30 -> 1 // Smooth: 720p30
                                v.height in 700..999 -> 2 // Smooth: 720p60
                                v.height >= 1000 -> 3 // Heavy on MT8127D: 1080p60 (selectable in Streams)
                                else -> 4
                            }
                        }.thenByDescending { it.height }
                    )
                    .distinctBy { "${it.height}_${if (it.fps > 30) 60 else 30}" }

                h264Adaptive.forEach { v ->
                    val res = if (v.height > 0) "${v.height}p" else v.resolution
                    val fpsTag = if (v.fps > 30) "${v.fps}fps" else ""
                    resultStreams.add(
                        StreamItem(
                            addonName = "YouTube",
                            title = "$res $fpsTag H.264 + AAC • $title".replace("  ", " ").trim(),
                            url = v.content,
                            externalUrl = watchUrl,
                            headers = mapOf("User-Agent" to USER_AGENT),
                            resolution = res,
                            codec = "H.264",
                            audio = "AAC",
                            tankFriendly = true,
                            audioUrl = bestAudio.content,
                            isYouTube = true,
                            ytId = vid
                        )
                    )
                }
            }

            // 4. Progressive muxed MP4 fallback (720p / 360p)
            info.videoStreams
                .filter { it.isUrl && it.content.startsWith("http") && it.height in 240..1080 }
                .sortedByDescending { it.height }
                .forEach { v ->
                    val res = if (v.height > 0) "${v.height}p" else v.resolution
                    resultStreams.add(
                        StreamItem(
                            addonName = "YouTube",
                            title = "$res Muxed MP4 • $title",
                            url = v.content,
                            externalUrl = watchUrl,
                            headers = mapOf("User-Agent" to USER_AGENT),
                            resolution = res,
                            codec = "H.264",
                            audio = "AAC",
                            tankFriendly = true,
                            isYouTube = true,
                            ytId = vid
                        )
                    )
                }

            // 5. HLS fallback if adaptive/muxed empty
            if (resultStreams.isEmpty() && !hlsUrl.isNullOrBlank()) {
                resultStreams.add(
                    StreamItem(
                        addonName = "YouTube",
                        title = "HLS Stream • $title",
                        url = hlsUrl,
                        externalUrl = watchUrl,
                        headers = mapOf("User-Agent" to USER_AGENT),
                        resolution = "AUTO",
                        codec = "HLS",
                        tankFriendly = true,
                        isYouTube = true,
                        ytId = vid
                    )
                )
            }

            // 6. YouTube closed captions normalized to WebVTT (fmt=vtt) for Media3 stability
            val subs = info.subtitles
                .filter { it.isUrl && it.content.startsWith("http") }
                .sortedWith(
                    compareBy<org.schabi.newpipe.extractor.stream.SubtitlesStream> { it.isAutoGenerated }
                        .thenByDescending { it.format?.suffix.equals("vtt", true) }
                )
                .distinctBy { "${it.languageTag.orEmpty().lowercase()}_${it.isAutoGenerated}" }
                .take(14)
                .mapIndexed { idx, sub ->
                    val autoTag = if (sub.isAutoGenerated) " (Auto)" else ""
                    ExternalSubtitle(
                        id = "yt_sub_$idx",
                        lang = (sub.languageTag ?: "EN").uppercase(),
                        url = normalizeYouTubeCaptionUrlToVtt(sub.content),
                        addonName = "YouTube$autoTag"
                    )
                }

            // 7. Related videos (already parsed in the same StreamInfo response — zero extra HTTP calls)
            val related = info.relatedItems
                .filterIsInstance<StreamInfoItem>()
                .mapNotNull { toVideoItem(it) }
                .filterNot { it.videoId == vid }
                .take(16)

            if (resultStreams.isEmpty()) {
                YouTubeResolvedPlayback(
                    title = title,
                    videoId = vid,
                    channelName = channelName,
                    thumbnailUrl = thumb,
                    durationSec = info.duration,
                    streams = emptyList(),
                    subtitles = subs,
                    relatedVideos = related,
                    isLive = isLive,
                    error = "No playable YouTube streams extracted."
                )
            } else {
                YouTubeResolvedPlayback(
                    title = title,
                    videoId = vid,
                    channelName = channelName,
                    thumbnailUrl = thumb,
                    durationSec = info.duration,
                    streams = resultStreams,
                    subtitles = subs,
                    relatedVideos = related,
                    isLive = isLive,
                    error = null
                )
            }
        }.getOrElse { e ->
            YouTubeResolvedPlayback(
                title = "YouTube Video",
                videoId = vid,
                streams = emptyList(),
                subtitles = emptyList(),
                relatedVideos = emptyList(),
                isLive = false,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }

    private fun pickBestAudio(
        audioStreams: List<AudioStream>,
        preferredLang: String,
        skipAd: Boolean
    ): AudioStream? {
        if (audioStreams.isEmpty()) return null
        return audioStreams
            .filter { it.isUrl && it.content.startsWith("http") }
            .maxByOrNull { a ->
                var score = 0
                val trackType = a.audioTrackType?.name.orEmpty().uppercase()
                val trackName = a.audioTrackName.orEmpty().lowercase()
                val localeLang = a.audioLocale?.language.orEmpty().lowercase()
                val isDescriptive = trackType.contains("DESCRIPTIVE") ||
                    trackName.contains("descriptive") ||
                    trackName.contains("audio description")

                if (skipAd && isDescriptive) score -= 500
                if (trackType == "ORIGINAL") score += 40
                if (preferredLang != "auto" && localeLang == preferredLang.lowercase()) score += 80
                if (a.format?.suffix.equals("m4a", true) || a.codec.orEmpty().contains("mp4a", true)) {
                    score += 30
                }
                score += (a.averageBitrate.coerceIn(0, 256) / 16)
                score
            }
    }

    private fun formatCompactViews(views: Long): String {
        if (views <= 0L) return ""
        return when {
            views >= 1_000_000_000L -> String.format("%.1fB views", views / 1_000_000_000.0)
            views >= 1_000_000L -> String.format("%.1fM views", views / 1_000_000.0)
            views >= 1_000L -> String.format("%.1fK views", views / 1_000.0)
            else -> "$views views"
        }
    }

    private class TankNewPipeDownloader : Downloader() {
        @Throws(IOException::class, ReCaptchaException::class)
        override fun execute(request: Request): Response {
            val httpMethod = request.httpMethod()
            val url = request.url()
            val dataToSend = request.dataToSend()

            val body = when {
                dataToSend != null -> dataToSend.toRequestBody(null)
                httpMethod.equals("POST", ignoreCase = true) || httpMethod.equals("PUT", ignoreCase = true) ->
                    ByteArray(0).toRequestBody(null)
                else -> null
            }

            val reqBuilder = okhttp3.Request.Builder()
                .method(httpMethod, body)
                .url(url)
                .header("User-Agent", USER_AGENT)

            for ((headerName, values) in request.headers()) {
                if (values.size > 1) {
                    reqBuilder.removeHeader(headerName)
                    values.forEach { reqBuilder.addHeader(headerName, it) }
                } else if (values.size == 1) {
                    reqBuilder.header(headerName, values[0])
                }
            }

            NetworkClient.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 429) {
                    throw ReCaptchaException("reCaptcha Challenge requested", url)
                }
                val bodyStr = resp.body?.string()
                val latestUrl = resp.request.url.toString()
                return Response(
                    resp.code,
                    resp.message,
                    resp.headers.toMultimap(),
                    bodyStr,
                    latestUrl
                )
            }
        }
    }
}
