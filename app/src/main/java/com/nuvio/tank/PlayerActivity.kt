package com.nuvio.tank

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import coil.Coil
import coil.load
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import android.app.ActivityManager
import android.text.Layout
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.ui.SubtitleView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import java.io.File
import kotlin.math.roundToLong
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Protocol
import java.util.concurrent.TimeUnit
import kotlin.math.pow

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity(), PlayerRemoteBus.PlayerController {

    private enum class MenuPage {
        ROOT, SUBTITLES, SUBTITLE_STYLE, AUDIO, VOLUME, ASPECT, SPEED, STREAMS, CHANNELS, SLEEP_TIMER, RELATED_YT
    }

    private val scope = MainScope()
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var subtitleOverlayView: SubtitleView
    private var mediaSourceFactory: DefaultMediaSourceFactory? = null
    private var bandwidthMeter: DefaultBandwidthMeter? = null
    @Volatile
    private var cachedRemoteState = RemotePlayerState()

    // Lazy AudioFlinger DSP effects (only instantiated when actively needed)
    private var activeAudioSessionId = C.AUDIO_SESSION_ID_UNSET
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var equalizer: Equalizer? = null

    // Custom non-focus-stealing HUD & overlays
    private lateinit var topOverlayBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var hintText: TextView
    private lateinit var topSubsBtn: Button
    private lateinit var topAudioBtn: Button
    private lateinit var topStreamsBtn: Button
    private lateinit var topChannelsBtn: Button
    private lateinit var topFavBtn: Button
    private lateinit var topInfoBtn: Button
    private lateinit var topMenuBtn: Button

    private lateinit var bottomSeekBar: LinearLayout
    private lateinit var playStateLabel: TextView
    private lateinit var timeLabel: TextView
    private lateinit var seekTrack: FrameLayout
    private lateinit var seekProgressFill: View
    private lateinit var seekBufferFill: View

    private lateinit var volumeHud: LinearLayout
    private lateinit var volumeLabel: TextView
    private lateinit var volumeBarFill: View
    private lateinit var statsOverlay: TextView
    private lateinit var skipSegmentBanner: Button
    private lateinit var nextEpBanner: Button
    private lateinit var quickMenuDrawer: FrameLayout
    private lateinit var quickMenuScroll: ScrollView
    private lateinit var quickMenuContent: LinearLayout
    private lateinit var ytLoadingOverlay: FrameLayout
    private lateinit var ytLoadingThumb: ImageView
    private lateinit var ytLoadingTitle: TextView

    // Session state
    private var contentId = ""
    private var contentType = "movie"
    private var contentName = ""
    private var contentPoster: String? = null
    private var videoId = ""
    private var displayTitle = ""
    private var seasonNum = 0
    private var episodeNum = 0
    private var episodeTitle = ""
    private var resumePosMs = 0L
    private var isLiveTv = false
    private var isAnimeTitle = false
    private var animeAudioPromptShown = false
    private var sessionAnimeAudioLang: String? = null
    private var openedForAnimeAudioPrompt = false
    private var youtubeVideoId: String? = null
    private var pendingYoutubeResolveJob: Job? = null

    private var streams: List<StreamItem> = emptyList()
    private var currentStreamIdx = 0
    private var episodes: List<EpisodeItem> = emptyList()
    private var liveChannels: List<LiveChannel> = emptyList()
    private var currentLiveChannelIdx = 0
    private var externalSubs: List<ExternalSubtitle> = emptyList()
    private var activeExternalSub: ExternalSubtitle? = null
    private var relatedYouTubeVideos: List<YouTubeVideoItem> = emptyList()

    // Skip Intro / SponsorBlock state
    private var skipSegments: List<SkipSegment> = emptyList()
    private val skippedSegmentIds = HashSet<String>()
    private var activeManualSkipSegment: SkipSegment? = null

    // External Subtitle Sync Offset & "Sync by Ear" state (-15000ms..+15000ms, 650ms debounced reload)
    private var subtitleOffsetMs = 0L
    private var syncEarHeardMs = -1L
    private var syncEarSawMs = -1L
    private var subtitleShiftDebounceJob: Job? = null

    // Duration Mismatch Guard & 7-Day Last Working Link tracking
    private var expectedRuntimeMs = 0L
    private var durationGuardChecked = false
    private var savedLastStreamForCurrent = false

    // Sleep Timer state
    private var sleepDeadlineMs = 0L
    private var sleepAtEndOfTitle = false

    // Playback, HUD, Menu & Key State
    private var appVolumePercent = 100 // 0..200 (0..100 perceptual curve, 105..200 LoudnessEnhancer)
    private var preMuteVolume = 100
    @Volatile
    private var audioOffsetMs: Int = 0 // -1000..+1000 ms live A/V sync offset (negative = Bluetooth late audio)
    private var currentSpeed = 1.0f
    private var showStats = false
    private var activeVideoDecoderName = ""
    private var activeAudioDecoderName = ""
    private var streamInfoShownForCurrent = false
    private var infoBannerHideJob: Job? = null
    private var channelMenuGroup = "All Channels"
    private var channelMenuPage = 0
    private var interactiveHudOpen = false
    private var seekBarVisible = false
    private var quickMenuOpen = false
    private var currentMenuPage = MenuPage.ROOT
    private var openedDirectlyToSubpage = false
    private var menuLongPressTriggered = false
    private var imdbIdOverride = ""

    private var failoverAttempts = 0
    private var bufferingStallSec = 0
    private var lastBufferingPosMs = -1L
    private var stallReconnectCount = 0
    @Volatile
    private var streamBytesReceived = 0L
    private var lastCheckedStreamBytes = 0L
    private var hasRenderedFirstFrame = false
    private var lastSeekAtMs = 0L
    private var forcedHlsRetry = false
    private var severeDropWindows = 0
    private var userManuallyPickedAudio = false
    private var lastAudioTrackSignature = ""
    private var autoSubApplied = false
    private var lastCloudPushedVideoId = ""
    private var lastCloudPushedPosMs = -1L

    // Symmetric DOWN/UP key tracker to prevent leaked ACTION_UP events
    private val consumedDownKeys = HashSet<Int>()

    private var volumeHideJob: Job? = null
    private var hudHideJob: Job? = null
    private var progressTickJob: Job? = null
    private var skipCheckJob: Job? = null
    private var seekRefreshJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Reclaim poster memory cache (& Live TV cache for VOD/YT) before ExoPlayer allocates its buffer pool on 1 GB RAM
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        // Always reclaim UI bitmap RAM & idle browsing sockets before ExoPlayer allocates its buffer on 1 GB RAM
        // (Coil's 48 MB flash disk cache stays intact so Home reloads posters locally in milliseconds on exit)
        runCatching { Coil.imageLoader(this).memoryCache?.clear() }
        NetworkClient.evictNonStreamingPools()

        val launchingLive = intent.getBooleanExtra("isLiveTv", false) ||
            intent.getStringExtra("type") == "live"
        val launchingYt = intent.getStringExtra("type") == "youtube" ||
            !intent.getStringExtra("pendingYoutubeVideoId").isNullOrBlank()
        if (!launchingLive) {
            LiveTvEngine.clearCache()
        }
        if (!launchingYt) {
            YouTubeStreamPrefetcher.clear()
        }
        val launchingLive = intent.getBooleanExtra("isLiveTv", false) ||
            intent.getStringExtra("type") == "live"
        if (!launchingLive) {
            LiveTvEngine.clearCache()
        }

        val initSettings = TankStorage.getSettings(this)
        appVolumePercent = initSettings.appVolumePercent.coerceIn(0, 200)
        if (appVolumePercent > 0) preMuteVolume = appVolumePercent
        audioOffsetMs = initSettings.audioOffsetMs.coerceIn(-1000, 1000)

        buildLayout()
        if (!loadSessionFromIntent(intent)) {
            UiHelpers.showQuickToast(this, "No playable streams passed")
            finish()
            return
        }
        PlayerRemoteBus.registerPlayer(this)
        startProgressTicker()
        startSkipAndSleepLoop()
    }

    // --- Phone Companion /remote Controller ---

    override fun onRemotePlayPause() = runOnUiThread {
        val exo = player ?: return@runOnUiThread
        exo.playWhenReady = !exo.playWhenReady
        showSeekBarTransient()
        refreshRemoteStateSnapshot()
    }

    override fun onRemoteSeekDelta(deltaMs: Long) = runOnUiThread {
        val exo = player ?: return@runOnUiThread
        if (isLiveTv || !exo.isCurrentMediaItemSeekable) return@runOnUiThread
        val dur = exo.duration.coerceAtLeast(0L)
        exo.seekTo((exo.currentPosition + deltaMs).coerceIn(0L, dur))
        showSeekBarTransient()
        refreshRemoteStateSnapshot()
    }

    override fun onRemoteSetVolume(percent: Int) = runOnUiThread {
        appVolumePercent = percent.coerceIn(0, 200)
        if (appVolumePercent > 0) preMuteVolume = appVolumePercent
        applySoftwareVolume()
        showVolumeHud()
        refreshRemoteStateSnapshot()
    }

    override fun onRemoteToggleMute() = runOnUiThread {
        toggleMute()
        refreshRemoteStateSnapshot()
    }

    override fun onRemoteZapChannel(delta: Int) = runOnUiThread {
        if (!isLiveTv || liveChannels.size <= 1) return@runOnUiThread
        val next = (currentLiveChannelIdx + delta + liveChannels.size) % liveChannels.size
        switchLiveChannel(next)
    }

    override fun getRemoteState(): RemotePlayerState = cachedRemoteState

    private fun refreshRemoteStateSnapshot() {
        val exo = player
        val posText = if (isLiveTv) {
            val nowShow = liveChannels.getOrNull(currentLiveChannelIdx)
                ?.let { LiveTvEngine.getNowNext(it).now?.title }
            if (!nowShow.isNullOrBlank()) "LIVE • $nowShow" else "LIVE"
        } else if (exo != null) {
            val dur = exo.duration.coerceAtLeast(0L)
            val pos = exo.currentPosition.coerceAtLeast(0L)
            "${UiHelpers.formatDurationMs(pos)} / ${if (dur > 0) UiHelpers.formatDurationMs(dur) else "--:--"}"
        } else ""

        cachedRemoteState = RemotePlayerState(
            active = exo != null,
            title = displayTitle,
            isPlaying = exo?.playWhenReady == true,
            isLiveTv = isLiveTv,
            volumePercent = appVolumePercent,
            positionText = posText,
            canZapChannels = isLiveTv && liveChannels.size > 1
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        saveProgressNow(pushToCloud = true)
        closeQuickMenu()
        hideAllHud()
        subtitleShiftDebounceJob?.cancel()
        if (!loadSessionFromIntent(intent)) {
            UiHelpers.showQuickToast(this, "Could not load cast stream")
        }
    }

    private fun loadSessionFromIntent(srcIntent: Intent): Boolean {
        contentId = srcIntent.getStringExtra("contentId") ?: ""
        contentType = srcIntent.getStringExtra("type") ?: "movie"
        contentName = srcIntent.getStringExtra("contentName") ?: ""
        contentPoster = srcIntent.getStringExtra("contentPoster")
        videoId = srcIntent.getStringExtra("videoId") ?: contentId
        displayTitle = srcIntent.getStringExtra("displayTitle") ?: contentName
        seasonNum = srcIntent.getIntExtra("season", 0)
        episodeNum = srcIntent.getIntExtra("episode", 0)
        episodeTitle = srcIntent.getStringExtra("episodeTitle") ?: ""
        resumePosMs = srcIntent.getLongExtra("resumePosMs", 0L)
        expectedRuntimeMs = srcIntent.getLongExtra("expectedRuntimeMs", 0L)
        imdbIdOverride = srcIntent.getStringExtra("imdbId") ?: ""
        isAnimeTitle = srcIntent.getBooleanExtra("isAnime", false)
        animeAudioPromptShown = false
        sessionAnimeAudioLang = null
        openedForAnimeAudioPrompt = false
        isLiveTv = srcIntent.getBooleanExtra("isLiveTv", false) || contentType == "live"
        currentStreamIdx = srcIntent.getIntExtra("streamIndex", 0)

        val sessionId = srcIntent.getLongExtra("sessionId", -1L)
        val payload = PlaybackSessionStore.get(sessionId)
        if (payload != null) {
            streams = payload.streams
            episodes = payload.episodes
            liveChannels = payload.liveChannels
            currentLiveChannelIdx = payload.liveChannelIndex
            externalSubs = payload.externalSubs
            youtubeVideoId = payload.youtubeVideoId
            relatedYouTubeVideos = payload.relatedYouTubeVideos
        } else {
            streams = AddonEngine.deserializeStreams(srcIntent.getStringExtra("streamsJson"))
            episodes = AddonEngine.deserializeEpisodes(srcIntent.getStringExtra("episodesJson"))
            liveChannels = emptyList()
            currentLiveChannelIdx = 0
            externalSubs = emptyList()
            youtubeVideoId = null
            relatedYouTubeVideos = emptyList()
        }

        if (youtubeVideoId.isNullOrBlank()) {
            youtubeVideoId = streams.getOrNull(currentStreamIdx)?.ytId
        }

        val pendingYtId = srcIntent.getStringExtra("pendingYoutubeVideoId")
        if (streams.isEmpty() && !pendingYtId.isNullOrBlank()) {
            releasePlayerOnly()
            val initialTitle = displayTitle
            val keepTrailerTitle = initialTitle.startsWith("Trailer", ignoreCase = true)
            youtubeVideoId = pendingYtId
            titleText.text = initialTitle
            updateHintText()
            updateTopBarVisibility()
            showYouTubeLoadingSplash(
                title = initialTitle,
                thumbUrl = srcIntent.getStringExtra("pendingYoutubeThumb")
                    ?: "https://i.ytimg.com/vi/$pendingYtId/hqdefault.jpg"
            )
            pendingYoutubeResolveJob?.cancel()
            pendingYoutubeResolveJob = scope.launch {
                var resolved = YouTubeStreamPrefetcher.getOrResolve(this@PlayerActivity, pendingYtId)
                if (resolved.streams.isEmpty()) {
                    // One automatic fresh native retry before giving up (never bounce out to external SmartTube)
                    resolved = YouTubeEngine.resolvePlayback(this@PlayerActivity, pendingYtId)
                }
                if (resolved.streams.isEmpty()) {
                    ytLoadingOverlay.visibility = View.GONE
                    UiHelpers.showQuickToast(
                        this@PlayerActivity,
                        "Could not play YouTube video natively: ${resolved.error ?: "unavailable"}",
                        long = true
                    )
                    finish()
                    return@launch
                }
                contentId = "yt_${resolved.videoId}"
                contentType = "youtube"
                contentName = if (keepTrailerTitle) contentName else resolved.title
                displayTitle = if (keepTrailerTitle) initialTitle else resolved.title
                isLiveTv = resolved.isLive
                youtubeVideoId = resolved.videoId
                streams = resolved.streams
                externalSubs = resolved.subtitles
                relatedYouTubeVideos = resolved.relatedVideos
                titleText.text = displayTitle
                updateHintText()
                updateTopBarVisibility()
                fetchSkipSegmentsAsync()
                startStream(0, 0L)
            }
            return true
        }

        if (streams.isEmpty()) return false
        ytLoadingOverlay.visibility = View.GONE

        if (isLiveTv) {
            liveChannels.getOrNull(currentLiveChannelIdx)?.let { ch ->
                LiveTvEngine.getNowNext(ch).now?.title?.let { nowTitle ->
                    displayTitle = "LIVE  •  ${ch.name}  —  $nowTitle"
                }
            }
        }
        titleText.text = displayTitle
        updateHintText()
        updateTopBarVisibility()

        skipSegments = emptyList()
        skippedSegmentIds.clear()
        activeManualSkipSegment = null
        skipSegmentBanner.visibility = View.GONE
        nextEpBanner.visibility = View.GONE
        subtitleOffsetMs = 0L
        syncEarHeardMs = -1L
        syncEarSawMs = -1L

        if (!isLiveTv && contentType != "youtube" && externalSubs.isEmpty()) {
            fetchExternalSubtitlesAsync()
        }
        fetchSkipSegmentsAsync()
        startStream(currentStreamIdx, if (isLiveTv) 0L else resumePosMs)
        return true
    }

    // =========================================================================
    // Layout & Lightweight Non-Focus-Stealing TV Transport HUD
    // =========================================================================

    private fun buildLayout() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        playerView = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            useController = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        playerView.subtitleView?.visibility = View.GONE
        applyAspectMode()
        root.addView(playerView)

        subtitleOverlayView = SubtitleView(this).apply {
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        applySubtitleStyle()
        root.addView(subtitleOverlayView)

        // Full-screen YouTube Thumbnail Backdrop shown while stream resolves/buffers
        ytLoadingOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        ytLoadingThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0.55f
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val ytBannerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiHelpers.roundedBg(context, Color.parseColor("#CC0A0B11"), ThemeColors.ACCENT, 1, 10)
            val h = UiHelpers.dp(context, 20)
            val v = UiHelpers.dp(context, 12)
            setPadding(h, v, h, v)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = UiHelpers.dp(context, 42) }
        }
        ytLoadingTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        val ytLoadingSub = TextView(this).apply {
            text = "Preparing playback..."
            setTextColor(ThemeColors.ACCENT)
            textSize = 12f
            setPadding(0, UiHelpers.dp(context, 4), 0, 0)
        }
        ytBannerBox.addView(ytLoadingTitle)
        ytBannerBox.addView(ytLoadingSub)
        ytLoadingOverlay.addView(ytLoadingThumb)
        ytLoadingOverlay.addView(ytBannerBox)
        root.addView(ytLoadingOverlay)

        // Top Interactive Pill Bar (shown when user presses OK; reachable via DPAD_UP while HUD is open)
        topOverlayBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#D90A0B11"))
            val hPad = UiHelpers.dp(context, 18)
            val vPad = UiHelpers.dp(context, 10)
            setPadding(hPad, vPad, hPad, vPad)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = UiHelpers.dp(context, 12) }
        }
        titleText = TextView(this).apply {
            text = displayTitle
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        hintText = TextView(this).apply {
            text = ""
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
        }
        titleCol.addView(titleText)
        titleCol.addView(hintText)
        topOverlayBar.addView(titleCol)

        fun makeTopPill(label: String, onClick: () -> Unit): Button = Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.BG_SURFACE, radiusDp = 6)
            isFocusable = true
            val ph = UiHelpers.dp(context, 11)
            val pv = UiHelpers.dp(context, 6)
            setPadding(ph, pv, ph, pv)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiHelpers.dp(context, 8) }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && interactiveHudOpen) scheduleHudAutoHide()
            }
            setOnClickListener { onClick() }
        }

        topSubsBtn = makeTopPill("Subtitles") { openQuickMenu(MenuPage.SUBTITLES) }
        topAudioBtn = makeTopPill("Audio") { openQuickMenu(MenuPage.AUDIO) }
        topStreamsBtn = makeTopPill("Streams") { openQuickMenu(MenuPage.STREAMS) }
        topChannelsBtn = makeTopPill("Channels") { openQuickMenu(MenuPage.CHANNELS) }
        topFavBtn = makeTopPill("☆ Favorite") { toggleCurrentLiveFavorite() }
        topInfoBtn = makeTopPill("Info") { toggleStreamInfoOverlay() }
        topMenuBtn = makeTopPill("Menu ☰") { openQuickMenu(MenuPage.ROOT) }

        topOverlayBar.addView(topSubsBtn)
        topOverlayBar.addView(topAudioBtn)
        topOverlayBar.addView(topStreamsBtn)
        topOverlayBar.addView(topChannelsBtn)
        topOverlayBar.addView(topFavBtn)
        topOverlayBar.addView(topInfoBtn)
        topOverlayBar.addView(topMenuBtn)
        root.addView(topOverlayBar)

        // Bottom Lightweight Transport & Seek Bar (never steals DPAD focus)
        bottomSeekBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#D90A0B11"))
            val hPad = UiHelpers.dp(context, 22)
            val vPad = UiHelpers.dp(context, 12)
            setPadding(hPad, vPad, hPad, vPad)
            visibility = View.GONE
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }
        playStateLabel = TextView(this).apply {
            text = "▶ Playing"
            setTextColor(ThemeColors.ACCENT)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        timeLabel = TextView(this).apply {
            text = "00:00 / 00:00"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
        }
        infoRow.addView(playStateLabel)
        infoRow.addView(timeLabel)

        seekTrack = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#2A2F42"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiHelpers.dp(context, 6)
            )
        }
        seekBufferFill = View(this).apply {
            setBackgroundColor(Color.parseColor("#475569"))
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        seekProgressFill = View(this).apply {
            setBackgroundColor(ThemeColors.ACCENT)
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        seekTrack.addView(seekBufferFill)
        seekTrack.addView(seekProgressFill)

        bottomSeekBar.addView(infoRow)
        bottomSeekBar.addView(seekTrack)
        root.addView(bottomSeekBar)

        // Software Volume & Boost HUD (0% - 200%)
        volumeHud = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiHelpers.roundedBg(
                context,
                Color.parseColor("#E610121C"),
                ThemeColors.ACCENT,
                strokeDp = 1,
                radiusDp = 10
            )
            val p = UiHelpers.dp(context, 14)
            setPadding(p, UiHelpers.dp(context, 10), p, UiHelpers.dp(context, 10))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                UiHelpers.dp(context, 250),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = UiHelpers.dp(context, 62) }
        }
        volumeLabel = TextView(this).apply {
            text = "Volume: 100%"
            setTextColor(Color.WHITE)
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        val volTrack = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#2A2F42"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiHelpers.dp(context, 6)
            ).apply { topMargin = UiHelpers.dp(context, 8) }
        }
        volumeBarFill = View(this).apply {
            setBackgroundColor(ThemeColors.ACCENT)
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        volTrack.addView(volumeBarFill)
        volumeHud.addView(volumeLabel)
        volumeHud.addView(volTrack)
        root.addView(volumeHud)

        // Stream Stats Overlay
        statsOverlay = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#CC0A0B11"))
            setTextColor(Color.parseColor("#A7F3D0"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            val p = UiHelpers.dp(context, 9)
            setPadding(p, p, p, p)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = UiHelpers.dp(context, 16)
                topMargin = UiHelpers.dp(context, 64)
            }
        }
        root.addView(statsOverlay)

        // Skip Intro / Recap Floating Pill (never auto-steals DPAD focus from ▲▼ Volume!)
        skipSegmentBanner = Button(this).apply {
            text = "OK  •  Skip Intro ⏭"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            isFocusable = false
            background = UiHelpers.roundedBg(
                context,
                Color.parseColor("#E6123A44"),
                ThemeColors.ACCENT,
                strokeDp = 2,
                radiusDp = 8
            )
            val h = UiHelpers.dp(context, 16)
            val v = UiHelpers.dp(context, 10)
            setPadding(h, v, h, v)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                rightMargin = UiHelpers.dp(context, 24)
                bottomMargin = UiHelpers.dp(context, 84)
            }
            setOnClickListener { triggerActiveSkipSegment() }
        }
        root.addView(skipSegmentBanner)

        // Next Episode Floating Banner (non-focus-stealing; triggered by OK when visible or click)
        nextEpBanner = Button(this).apply {
            text = "Next Episode  ▶"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            isFocusable = false
            background = UiHelpers.roundedBg(
                context,
                Color.parseColor("#E6123A44"),
                ThemeColors.ACCENT,
                strokeDp = 2,
                radiusDp = 8
            )
            val h = UiHelpers.dp(context, 16)
            val v = UiHelpers.dp(context, 10)
            setPadding(h, v, h, v)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                rightMargin = UiHelpers.dp(context, 24)
                bottomMargin = UiHelpers.dp(context, 84)
            }
            setOnClickListener { playNextEpisode() }
        }
        root.addView(nextEpBanner)

        // Right-Side Scroll-Preserving Direct-Picker Quick Menu Drawer
        quickMenuDrawer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F210121C"))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                UiHelpers.dp(context, 344),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END
            )
        }
        quickMenuScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            val p = UiHelpers.dp(context, 16)
            setPadding(p, p, p, p)
        }
        quickMenuContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        quickMenuScroll.addView(quickMenuContent)
        quickMenuDrawer.addView(quickMenuScroll)
        root.addView(quickMenuDrawer)

        setContentView(root)
    }

    private fun updateHintText() {
        hintText.text = when {
            isLiveTv && liveChannels.size > 1 -> "▲ Top Controls / Volume  •  ◀▶ Zap Channels  •  ☰ Menu"
            isLiveTv -> "▲ Top Controls / Volume  •  ☰ Menu  •  Back Hide"
            else -> "▲ Top Controls  •  ◀▶ Seek 15s  •  ☰ Menu  •  Back Hide"
        }
    }

    private fun updateTopBarVisibility() {
        topSubsBtn.visibility = if (isLiveTv) View.GONE else View.VISIBLE
        topStreamsBtn.visibility = if (streams.size > 1) View.VISIBLE else View.GONE
        topChannelsBtn.visibility = if (isLiveTv && liveChannels.size > 1) View.VISIBLE else View.GONE
        val curCh = if (isLiveTv) liveChannels.getOrNull(currentLiveChannelIdx) else null
        if (curCh != null) {
            val isFav = curCh.channelKey in TankStorage.getFavoriteChannels(this)
            topFavBtn.visibility = View.VISIBLE
            topFavBtn.text = if (isFav) "★ Favorited" else "☆ Favorite"
            topFavBtn.setTextColor(if (isFav) ThemeColors.BADGE_WARN_TEXT else ThemeColors.TEXT_PRIMARY)
        } else {
            topFavBtn.visibility = View.GONE
        }
    }

    private fun toggleCurrentLiveFavorite(): Boolean {
        val curCh = liveChannels.getOrNull(currentLiveChannelIdx) ?: return false
        val added = TankStorage.toggleFavoriteChannel(this, curCh.channelKey)
        updateTopBarVisibility()
        UiHelpers.showQuickToast(
            this,
            if (added) "★ Added ${curCh.name} to Favorites" else "Removed ${curCh.name} from Favorites"
        )
        return added
    }

    private fun showYouTubeLoadingSplash(title: String, thumbUrl: String?) {
        ytLoadingTitle.text = title
        if (!thumbUrl.isNullOrBlank()) {
            ytLoadingThumb.load(thumbUrl) {
                size(640, 360)
                crossfade(false)
            }
        } else {
            ytLoadingThumb.setImageDrawable(null)
        }
        ytLoadingOverlay.visibility = View.VISIBLE
    }

    // =========================================================================
    // HUD Visibility Helpers (Seek-Only vs Interactive HUD)
    // =========================================================================

    private fun showSeekBarTransient() {
        if (quickMenuOpen) return
        seekBarVisible = true
        bottomSeekBar.visibility = View.VISIBLE
        if (!interactiveHudOpen) topOverlayBar.visibility = View.GONE
        updateSeekBarUi()
        startSeekBarRefreshLoop()
        scheduleHudAutoHide(3500L)
    }

    private fun showInteractiveHud() {
        if (quickMenuOpen) return
        interactiveHudOpen = true
        seekBarVisible = true
        topOverlayBar.visibility = View.VISIBLE
        bottomSeekBar.visibility = View.VISIBLE
        updateSeekBarUi()
        startSeekBarRefreshLoop()
        scheduleHudAutoHide(5500L)
    }

    private fun hideAllHud() {
        hudHideJob?.cancel()
        seekRefreshJob?.cancel()
        interactiveHudOpen = false
        seekBarVisible = false
        topOverlayBar.visibility = View.GONE
        bottomSeekBar.visibility = View.GONE
    }

    private fun scheduleHudAutoHide(timeoutMs: Long = 5000L) {
        hudHideJob?.cancel()
        hudHideJob = scope.launch {
            delay(timeoutMs)
            if (interactiveHudOpen && isTopBarFocused() && player?.playWhenReady == false) {
                return@launch
            }
            hideAllHud()
        }
    }

    private fun isTopBarFocused(): Boolean {
        val focused = currentFocus ?: return false
        return focused === topSubsBtn ||
            focused === topAudioBtn ||
            focused === topStreamsBtn ||
            focused === topChannelsBtn ||
            focused === topFavBtn ||
            focused === topInfoBtn ||
            focused === topMenuBtn
    }

    private fun focusFirstVisibleTopPill() {
        listOf(topSubsBtn, topAudioBtn, topStreamsBtn, topChannelsBtn, topFavBtn, topInfoBtn, topMenuBtn)
            .firstOrNull { it.visibility == View.VISIBLE }
            ?.requestFocus()
    }

    private fun startSeekBarRefreshLoop() {
        seekRefreshJob?.cancel()
        seekRefreshJob = scope.launch {
            while (seekBarVisible || interactiveHudOpen) {
                updateSeekBarUi()
                delay(500)
            }
        }
    }

    private fun updateSeekBarUi() {
        val exo = player ?: return
        val playing = exo.playWhenReady && exo.playbackState != Player.STATE_ENDED
        val stateWord = when {
            exo.playbackState == Player.STATE_BUFFERING -> "⏳ Buffering..."
            isLiveTv && playing -> "● LIVE"
            playing -> "▶ Playing"
            else -> "⏸ Paused"
        }
        val sleepTag = sleepStatusShort()?.let { "  •  🌙 $it" } ?: ""
        playStateLabel.text = "$stateWord  •  Vol $appVolumePercent%$sleepTag"

        if (isLiveTv) {
            val ch = liveChannels.getOrNull(currentLiveChannelIdx)
            val nowProg = ch?.let { LiveTvEngine.getNowNext(it).now }
            if (nowProg != null) {
                timeLabel.text = "CH ${currentLiveChannelIdx + 1}/${liveChannels.size} • ${nowProg.timeWindow()}"
                seekTrack.visibility = View.VISIBLE
                val trackW = seekTrack.width
                if (trackW > 0) {
                    val pct = nowProg.progressPercent()
                    val progW = (trackW * pct / 100).coerceIn(0, trackW)
                    seekProgressFill.layoutParams = FrameLayout.LayoutParams(progW, ViewGroup.LayoutParams.MATCH_PARENT)
                    seekBufferFill.layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
                }
            } else {
                timeLabel.text = if (liveChannels.size > 1) "CH ${currentLiveChannelIdx + 1}/${liveChannels.size} • LIVE" else "LIVE"
                seekTrack.visibility = View.GONE
            }
            return
        }

        seekTrack.visibility = View.VISIBLE
        val dur = exo.duration.coerceAtLeast(0L)
        val pos = exo.currentPosition.coerceIn(0L, dur.coerceAtLeast(1L))
        val buf = exo.bufferedPosition.coerceIn(0L, dur.coerceAtLeast(1L))
        timeLabel.text = "${UiHelpers.formatDurationMs(pos)} / ${if (dur > 0) UiHelpers.formatDurationMs(dur) else "--:--"}"

        val trackW = seekTrack.width
        if (trackW > 0 && dur > 0L) {
            val progW = ((pos.toDouble() / dur.toDouble()) * trackW).toInt().coerceIn(0, trackW)
            val bufW = ((buf.toDouble() / dur.toDouble()) * trackW).toInt().coerceIn(0, trackW)
            seekProgressFill.layoutParams = FrameLayout.LayoutParams(progW, ViewGroup.LayoutParams.MATCH_PARENT)
            seekBufferFill.layoutParams = FrameLayout.LayoutParams(bufW, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }

    // =========================================================================
    // Playback Lifecycle, FFmpeg Stereo Downmix (1ch..8ch -> 2ch) & Failover
    // =========================================================================

    private class OffsetAudioSink(
        private val delegate: AudioSink,
        private val offsetUsProvider: () -> Long
    ) : AudioSink by delegate {
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
            val pos = delegate.getCurrentPositionUs(sourceEnded)
            if (pos == AudioSink.CURRENT_POSITION_NOT_SET) return pos
            val offsetUs = offsetUsProvider()
            return if (offsetUs == 0L) pos else (pos + offsetUs).coerceAtLeast(0L)
        }
    }

    private fun formatAudioOffsetMs(ms: Int): String = when {
        ms == 0 -> "0 ms"
        ms < 0 -> "$ms ms (Audio Late / BT)"
        else -> "+$ms ms (Audio Early)"
    }

    private fun buildStereoDownmixMatrix(inputChannels: Int): ChannelMixingMatrix {
        // Explicit ITU/Dolby downmix weights + 1ch mono -> 2ch stereo upmix for Bluetooth A2DP
        val coeffs = when (inputChannels) {
            1 -> floatArrayOf(1f, 1f) // Upmix mono cleanly to L + R stereo
            2 -> floatArrayOf(1f, 0f, 0f, 1f)
            3 -> floatArrayOf(
                0.70f, 0.00f, // FL
                0.00f, 0.70f, // FR
                0.50f, 0.50f  // FC
            )
            4 -> floatArrayOf(
                0.65f, 0.00f, // FL
                0.00f, 0.65f, // FR
                0.45f, 0.00f, // BL
                0.00f, 0.45f  // BR
            )
            5 -> floatArrayOf(
                0.58f, 0.00f, // FL
                0.00f, 0.58f, // FR
                0.41f, 0.41f, // FC
                0.41f, 0.00f, // BL
                0.00f, 0.41f  // BR
            )
            6 -> floatArrayOf(
                0.55f, 0.00f, // FL
                0.00f, 0.55f, // FR
                0.39f, 0.39f, // FC
                0.15f, 0.15f, // LFE
                0.39f, 0.00f, // BL/SL
                0.00f, 0.39f  // BR/SR
            )
            7 -> floatArrayOf(
                0.52f, 0.00f, // FL
                0.00f, 0.52f, // FR
                0.37f, 0.37f, // FC
                0.14f, 0.14f, // LFE
                0.28f, 0.28f, // BC
                0.35f, 0.00f, // SL
                0.00f, 0.35f  // SR
            )
            else -> floatArrayOf( // 8ch (7.1)
                0.48f, 0.00f, // FL
                0.00f, 0.48f, // FR
                0.34f, 0.34f, // FC
                0.12f, 0.12f, // LFE
                0.32f, 0.00f, // BL
                0.00f, 0.32f, // BR
                0.32f, 0.00f, // SL
                0.00f, 0.32f  // SR
            )
        }
        return ChannelMixingMatrix(inputChannels, 2, coeffs)
    }

    private fun startStream(index: Int, seekMs: Long, forceHlsMime: Boolean = false) {
        val stream = streams.getOrNull(index) ?: return
        val url = stream.url ?: stream.externalUrl ?: return
        currentStreamIdx = index
        forcedHlsRetry = forceHlsMime
        bufferingStallSec = 0
        lastBufferingPosMs = -1L
        stallReconnectCount = 0
        streamBytesReceived = 0L
        lastCheckedStreamBytes = 0L
        hasRenderedFirstFrame = false
        lastSeekAtMs = SystemClock.elapsedRealtime()
        subtitleOverlayView.setCues(emptyList())
        severeDropWindows = 0
        userManuallyPickedAudio = false
        lastAudioTrackSignature = ""
        autoSubApplied = false
        activeExternalSub = null
        subtitleOffsetMs = 0L
        syncEarHeardMs = -1L
        syncEarSawMs = -1L
        durationGuardChecked = false
        savedLastStreamForCurrent = false
        activeVideoDecoderName = ""
        activeAudioDecoderName = ""
        streamInfoShownForCurrent = false
        infoBannerHideJob?.cancel()
        if (!showStats) statsOverlay.visibility = View.GONE

        releasePlayerOnly()

        // Isolated streaming OkHttpClient (own Dispatcher + ConnectionPool + IPv4-first DNS)
        // YouTube adaptive URLs are wrapped in 2 MB Range chunks to bypass googlevideo.com throttling
        val isYouTubeStream = stream.isYouTube || contentType == "youtube" ||
            url.contains("googlevideo.com", ignoreCase = true)
        val streamHttpClient = if (isYouTubeStream) {
            NetworkClient.youtubeStreamingHttpClient
        } else {
            NetworkClient.streamingHttpClient
        }
        val okHttpFactory = OkHttpDataSource.Factory(streamHttpClient).apply {
            val hasCustomUa = stream.headers.keys.any { it.equals("User-Agent", ignoreCase = true) }
            if (!hasCustomUa) {
                setUserAgent("Mozilla/5.0 (Linux; Android 5.1; AFTM) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
            }
            if (stream.headers.isNotEmpty()) setDefaultRequestProperties(stream.headers)
        }

        val byteTracker: (Int) -> Unit = { n -> streamBytesReceived += n }
        val httpFactory = when {
            isYouTubeStream -> ChunkedYouTubeDataSource.Factory(
                okHttpFactory,
                chunkSizeBytes = ChunkedYouTubeDataSource.DEFAULT_CHUNK_SIZE_BYTES,
                onBytesRead = byteTracker
            )
            !isLiveTv -> ResumableVodDataSource.Factory(
                okHttpFactory,
                onBytesRead = byteTracker
            )
            else -> ByteCountingDataSource.Factory(
                okHttpFactory,
                onBytesRead = byteTracker
            )
        }
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)

        val extractorsFactory = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
            .setTsExtractorTimestampSearchBytes(188 * 1200)

        val msFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(6))
        mediaSourceFactory = msFactory

        val settings = TankStorage.getSettings(this)
        // Jellyfin's extension is audio-only, so PREFER keeps hardware H.264 video while guaranteeing
        // FFmpeg decodes EAC3/AC3/DTS/TrueHD/Opus/FLAC cleanly into our Bluetooth stereo downmixer
        val extMode = if (settings.preferFfmpegAudio) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
        }

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                val downmix = ChannelMixingAudioProcessor().apply {
                    for (ch in 1..8) {
                        putChannelMixingMatrix(buildStereoDownmixMatrix(ch))
                    }
                }
                val baseSink = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(downmix))
                    .build()
                return OffsetAudioSink(baseSink) { audioOffsetMs * 1000L }
            }
        }.setExtensionRendererMode(extMode)
            .setEnableDecoderFallback(true)

        val trackSelector = DefaultTrackSelector(this).apply {
            val builder = buildUponParameters()
                .setExceedRendererCapabilitiesIfNecessary(true)

            val targetAudioLang = (if (isAnimeTitle) sessionAnimeAudioLang else null)
                ?: MediaClassifier.effectiveAudioLang(isAnimeTitle, settings)
            if (!targetAudioLang.isNullOrBlank() && targetAudioLang != "auto") {
                builder.setPreferredAudioLanguages(*langAliases(targetAudioLang))
            }
            when (settings.preferredSubLang) {
                "off" -> builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                "auto" -> builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                else -> {
                    builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    builder.setPreferredTextLanguages(*langAliases(settings.preferredSubLang))
                }
            }
            parameters = builder.build()
        }

        // Right-sized 1 GB RAM buffer profiles with backBuffer = 0 so 100% of allocated buffer is AHEAD of playhead:
        // - Live TV: 12s..25s (16 MB cap, 2.0s start / 4.5s after-rebuffer)
        // - VOD / YouTube: 25s..50s (32 MB cap when largeHeap >= 160 MB else 24 MB, 2.0s start / 5.0s after-rebuffer)
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        val vodBufferBytes = if (maxHeapMb >= 160L) 32 * 1024 * 1024 else 24 * 1024 * 1024
        val loadControl = if (isLiveTv) {
            DefaultLoadControl.Builder()
                .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
                .setBufferDurationsMs(12_000, 25_000, 2_000, 4_500)
                .setTargetBufferBytes(16 * 1024 * 1024)
                .setBackBuffer(0, false)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
        } else {
            DefaultLoadControl.Builder()
                .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
                .setBufferDurationsMs(25_000, 50_000, 2_000, 5_000)
                .setTargetBufferBytes(vodBufferBytes)
                .setBackBuffer(0, false)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
        }

        val bwMeter = DefaultBandwidthMeter.Builder(this).build()
        bandwidthMeter = bwMeter

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(msFactory)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bwMeter)
            .build()

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSessionIdChanged(
                eventTime: AnalyticsListener.EventTime,
                audioSessionId: Int
            ) {
                activeAudioSessionId = audioSessionId
                syncAudioEffects()
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                activeVideoDecoderName = decoderName
                if (showStats || statsOverlay.visibility == View.VISIBLE) updateStatsOverlay(force = true)
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                activeAudioDecoderName = decoderName
                if (showStats || statsOverlay.visibility == View.VISIBLE) updateStatsOverlay(force = true)
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                if (isLiveTv || elapsedMs <= 0L) return
                val dropRatePerSec = (droppedFrames * 1000f) / elapsedMs.toFloat()
                if (droppedFrames >= 20 && dropRatePerSec >= 12f) {
                    severeDropWindows++
                    if (severeDropWindows >= 2) {
                        severeDropWindows = 0
                        val curSettings = TankStorage.getSettings(this@PlayerActivity)
                        val nextIdx = findNextCandidateStream(currentStreamIdx)
                        if (curSettings.autoFailover && failoverAttempts < 3 && nextIdx != null) {
                            failoverAttempts++
                            val pos = exo.currentPosition.coerceAtLeast(seekMs)
                            val nextS = streams[nextIdx]
                            UiHelpers.showQuickToast(
                                this@PlayerActivity,
                                "Heavy frame drops detected. Switching to ${nextS.resolution} ${nextS.codec}...",
                                long = true
                            )
                            startStream(nextIdx, pos)
                        } else {
                            UiHelpers.showQuickToast(
                                this@PlayerActivity,
                                "Stream is dropping heavy frames. Press ☰ Menu to pick an H.264 stream.",
                                long = true
                            )
                        }
                    }
                } else {
                    severeDropWindows = 0
                }
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                hasRenderedFirstFrame = true
                ytLoadingOverlay.visibility = View.GONE
            }

            override fun onTracksChanged(tracks: Tracks) {
                val audioSig = buildAudioTrackSignature(tracks)
                val audioChanged = audioSig.isNotEmpty() && audioSig != lastAudioTrackSignature
                if (audioChanged) {
                    lastAudioTrackSignature = audioSig
                    if (!userManuallyPickedAudio) {
                        applySmartAudioSelection(exo, tracks)
                    }
                }
                if (!autoSubApplied && !isLiveTv && activeExternalSub == null &&
                    tracks.groups.any { it.type == C.TRACK_TYPE_TEXT }
                ) {
                    autoSubApplied = true
                    applySmartSubtitleSelection(exo, tracks)
                }
                if (showStats) updateStatsOverlay()
            }

            override fun onCues(cueGroup: CueGroup) {
                if (cueGroup.cues.isEmpty()) {
                    subtitleOverlayView.setCues(emptyList())
                    return
                }
                val normalized = cueGroup.cues.map { cue ->
                    if (cue.bitmap != null) {
                        cue
                    } else {
                        cue.buildUpon()
                            .setTextAlignment(Layout.Alignment.ALIGN_CENTER)
                            .setMultiRowAlignment(Layout.Alignment.ALIGN_CENTER)
                            .setPosition(Cue.DIMEN_UNSET)
                            .setPositionAnchor(Cue.TYPE_UNSET)
                            .setSize(Cue.DIMEN_UNSET)
                            .setLine(Cue.DIMEN_UNSET, Cue.TYPE_UNSET)
                            .setLineAnchor(Cue.TYPE_UNSET)
                            .build()
                    }
                }
                subtitleOverlayView.setCues(normalized)
            }

            override fun onPlayerError(error: PlaybackException) {
                val isParseError = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                if (isLiveTv && !forcedHlsRetry && isParseError) {
                    startStream(currentStreamIdx, 0L, forceHlsMime = true)
                    return
                }

                val curSettings = TankStorage.getSettings(this@PlayerActivity)
                val resumeAt = if (isLiveTv) 0L else exo.currentPosition.coerceAtLeast(seekMs)
                if (!isLiveTv && curSettings.autoFailover && failoverAttempts < 3) {
                    val nextIdx = findNextCandidateStream(currentStreamIdx)
                    if (nextIdx != null) {
                        failoverAttempts++
                        val nextS = streams[nextIdx]
                        UiHelpers.showQuickToast(
                            this@PlayerActivity,
                            "Decode failed (${error.errorCodeName}). Switching to: ${nextS.resolution} ${nextS.codec}...",
                            long = true
                        )
                        startStream(nextIdx, resumeAt)
                        return
                    }
                }
                ytLoadingOverlay.visibility = View.GONE
                val curS = streams.getOrNull(currentStreamIdx)
                val curCh = liveChannels.getOrNull(currentLiveChannelIdx)
                val is4kLikely = (curS?.resolution == "4K") ||
                    (isLiveTv && curCh != null && MediaClassifier.isLikely4kLiveChannel(curCh.name, curCh.group, curCh.url))
                UiHelpers.showQuickToast(
                    this@PlayerActivity,
                    MediaClassifier.friendlyPlaybackError(error, is4kLikely),
                    long = true
                )
                openQuickMenu(
                    when {
                        isLiveTv && liveChannels.size > 1 -> MenuPage.CHANNELS
                        streams.size > 1 -> MenuPage.STREAMS
                        else -> MenuPage.ROOT
                    }
                )
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    failoverAttempts = 0
                    bufferingStallSec = 0
                    lastBufferingPosMs = -1L
                    stallReconnectCount = 0
                    applySoftwareVolume()
                    if (!savedLastStreamForCurrent && !isLiveTv && contentType != "youtube") {
                        savedLastStreamForCurrent = true
                        streams.getOrNull(currentStreamIdx)?.let { curS ->
                            TankStorage.saveLastWorkingStream(
                                this@PlayerActivity,
                                videoId,
                                AddonEngine.streamFingerprint(curS)
                            )
                        }
                    }
                    if (!durationGuardChecked && !isLiveTv && expectedRuntimeMs > 10L * 60_000L && exo.duration > 60_000L) {
                        durationGuardChecked = true
                        val diffRatio = kotlin.math.abs(exo.duration - expectedRuntimeMs).toDouble() / expectedRuntimeMs.toDouble()
                        val threshold = if (contentType == "series") 0.25 else 0.12
                        if (diffRatio > threshold) {
                            val actualMin = exo.duration / 60_000L
                            val expectMin = expectedRuntimeMs / 60_000L
                            UiHelpers.showQuickToast(
                                this@PlayerActivity,
                                "⚠ Duration mismatch: file is ${actualMin}m vs expected ${expectMin}m (press ☰ to switch stream)",
                                long = true
                            )
                        }
                    }
                    if (showStats) {
                        updateStatsOverlay(force = true)
                    } else if (!streamInfoShownForCurrent && TankStorage.getSettings(this@PlayerActivity).showStreamInfoOnStart) {
                        streamInfoShownForCurrent = true
                        showTransientStreamInfoBanner()
                    }
                } else if (state == Player.STATE_ENDED) {
                    saveProgressNow(pushToCloud = true)
                    if (sleepAtEndOfTitle) {
                        triggerSleepExit("Sleep timer: end of title reached")
                        return
                    }
                }
                if (seekBarVisible) updateSeekBarUi()
                refreshRemoteStateSnapshot()
            }
        })

        player = exo
        playerView.player = exo
        if (!isLiveTv) exo.setPlaybackParameters(PlaybackParameters(currentSpeed))

        applyMediaSourceForStream(exo, stream, externalSub = null, localSubOverride = null, forceHlsMime = forceHlsMime)
        if (!isLiveTv && seekMs > 5_000) exo.seekTo(seekMs)
        exo.prepare()
        exo.playWhenReady = true

        activeAudioSessionId = exo.audioSessionId
        syncAudioEffects()
    }

    private fun applyMediaSourceForStream(
        exo: ExoPlayer,
        stream: StreamItem,
        externalSub: ExternalSubtitle?,
        localSubOverride: Pair<Uri, String>? = null,
        forceHlsMime: Boolean = false
    ) {
        val videoUrl = stream.url ?: stream.externalUrl ?: return
        val videoItem = buildMediaItem(videoUrl, externalSub, localSubOverride, forceHlsMime)
        val msFactory = mediaSourceFactory
        val separateAudioUrl = stream.audioUrl

        if (!separateAudioUrl.isNullOrBlank() && msFactory != null) {
            val videoSource = msFactory.createMediaSource(videoItem)
            val audioSource = msFactory.createMediaSource(MediaItem.fromUri(separateAudioUrl))
            exo.setMediaSource(MergingMediaSource(videoSource, audioSource))
        } else {
            exo.setMediaItem(videoItem)
        }
    }

    private fun buildMediaItem(
        streamUrl: String,
        externalSub: ExternalSubtitle?,
        localSubOverride: Pair<Uri, String>? = null,
        forceHlsMime: Boolean = false
    ): MediaItem {
        val builder = MediaItem.Builder().setUri(streamUrl)
        if (forceHlsMime) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        if (externalSub != null) {
            val subUri: Uri
            val mime: String
            if (localSubOverride != null) {
                subUri = localSubOverride.first
                mime = localSubOverride.second
            } else {
                subUri = Uri.parse(externalSub.url)
                val lower = externalSub.url.lowercase()
                mime = when {
                    lower.contains(".vtt") || lower.contains("fmt=vtt") || lower.contains("fmt=srv") -> MimeTypes.TEXT_VTT
                    lower.contains(".ttml") || lower.contains("fmt=ttml") -> MimeTypes.APPLICATION_TTML
                    lower.contains(".ass") || lower.contains(".ssa") -> MimeTypes.TEXT_SSA
                    else -> MimeTypes.APPLICATION_SUBRIP
                }
            }
            val subCfg = MediaItem.SubtitleConfiguration.Builder(subUri)
                .setMimeType(mime)
                .setLanguage(externalSub.lang)
                .setLabel("${externalSub.lang} (${externalSub.addonName})")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(subCfg))
        }
        return builder.build()
    }

    // =========================================================================
    // Debounced External Subtitle Timing Shift (cacheDir + 650ms debounce)
    // =========================================================================

    private fun scheduleExternalSubtitleShiftReload() {
        val sub = activeExternalSub ?: return
        subtitleShiftDebounceJob?.cancel()
        subtitleShiftDebounceJob = scope.launch {
            delay(650L)
            val exo = player ?: return@launch
            val curStream = streams.getOrNull(currentStreamIdx) ?: return@launch
            val prepared = SubtitleShiftHelper.prepareShiftedSubtitle(this@PlayerActivity, sub.url, subtitleOffsetMs)
            if (prepared == null) {
                UiHelpers.showQuickToast(this@PlayerActivity, "Could not shift external subtitle")
                return@launch
            }
            val curPos = exo.currentPosition
            val wasPlaying = exo.playWhenReady
            autoSubApplied = true
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()
            applyMediaSourceForStream(exo, curStream, externalSub = sub, localSubOverride = prepared)
            exo.seekTo(curPos)
            exo.prepare()
            exo.playWhenReady = wasPlaying
            UiHelpers.showQuickToast(this@PlayerActivity, "Subtitle sync applied (${formatOffsetSec(subtitleOffsetMs)})")
        }
    }

    private fun formatOffsetSec(ms: Long): String {
        val sec = ms / 1000.0
        return if (ms > 0) String.format("+%.2fs", sec) else String.format("%.2fs", sec)
    }

    private fun applySyncByEarDelta() {
        val rawDelta = syncEarHeardMs - syncEarSawMs
        syncEarHeardMs = -1L
        syncEarSawMs = -1L
        val rounded = ((rawDelta / 50.0).roundToLong() * 50L)
        if (kotlin.math.abs(rounded) in 100L..15_000L) {
            subtitleOffsetMs = (subtitleOffsetMs + rounded).coerceIn(-15_000L, 15_000L)
            UiHelpers.showQuickToast(this, "Sync by Ear: shifting subtitles ${formatOffsetSec(subtitleOffsetMs)}")
            scheduleExternalSubtitleShiftReload()
        } else {
            UiHelpers.showQuickToast(this, "Sync by Ear ignored (gap must be 0.1s–15s)")
        }
    }

    // =========================================================================
    // Smart Audio & Subtitle Selection (Strict Anti-AD + Foreign Penalty)
    // =========================================================================

    private fun langAliases(code: String): Array<String> = when (code.lowercase()) {
        "en" -> arrayOf("en", "eng", "en-US", "en-GB", "en-AU")
        "ja" -> arrayOf("ja", "jpn")
        "es" -> arrayOf("es", "spa", "es-419", "es-ES")
        "fr" -> arrayOf("fr", "fra", "fre")
        "hi" -> arrayOf("hi", "hin")
        "de" -> arrayOf("de", "deu", "ger")
        "ar" -> arrayOf("ar", "ara")
        else -> arrayOf(code.lowercase())
    }

    private fun buildAudioTrackSignature(tracks: Tracks): String {
        val sb = StringBuilder()
        tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.forEach { g ->
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                sb.append(f.id).append(':').append(f.language).append(':').append(f.label).append('|')
            }
        }
        return sb.toString()
    }

    private fun applySmartAudioSelection(exo: ExoPlayer, tracks: Tracks) {
        val s = TankStorage.getSettings(this)
        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audioGroups.isEmpty()) return

        val effectiveLang = (if (isAnimeTitle) sessionAnimeAudioLang else null)
            ?: MediaClassifier.effectiveAudioLang(isAnimeTitle, s)
        val distinctNonAdLangs = LinkedHashSet<String>()
        audioGroups.forEach { g ->
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i, true)) continue
                val f = g.getTrackFormat(i)
                if (s.skipAudioDescription && isAudioDescriptionOrCommentary(f)) continue
                val normLang = f.language.orEmpty().trim().lowercase()
                    .substringBefore("-").substringBefore("_")
                    .ifBlank { "und_$i" }
                distinctNonAdLangs.add(normLang)
            }
        }
        if (effectiveLang == null && distinctNonAdLangs.size > 1 && !animeAudioPromptShown && !quickMenuOpen) {
            animeAudioPromptShown = true
            openedForAnimeAudioPrompt = true
            UiHelpers.showQuickToast(this, "Multiple anime audio languages — choose your preferred track")
            openQuickMenu(MenuPage.AUDIO)
            return
        }
        val targetLang = effectiveLang ?: "ja"

        var bestGroup: Tracks.Group? = null
        var bestIdx = -1
        var bestScore = Int.MIN_VALUE

        audioGroups.forEach { group ->
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i, true)) continue
                val fmt = group.getTrackFormat(i)
                var score = 0

                val isAd = isAudioDescriptionOrCommentary(fmt)
                if (s.skipAudioDescription && isAd) {
                    score -= 500
                }

                if (targetLang != "auto") {
                    val rawLang = fmt.language.orEmpty().trim().lowercase()
                    val isUnd = rawLang.isBlank() || rawLang == "und" || rawLang == "zxx"
                    when {
                        matchesLanguage(fmt, targetLang) -> score += 200
                        isUnd && !hasExplicitForeignLabel(fmt.label, targetLang) -> score += 20
                        else -> score -= 120
                    }
                }

                if ((fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) score += 8
                if (fmt.channelCount >= 6 && !isAd) score += 12

                val mime = fmt.sampleMimeType.orEmpty().lowercase()
                if (mime.contains("eac3") || mime.contains("ac3") || mime.contains("aac") || mime.contains("dts")) {
                    score += 4
                }

                if (score > bestScore) {
                    bestScore = score
                    bestGroup = group
                    bestIdx = i
                }
            }
        }

        val chosen = bestGroup ?: return
        if (bestIdx >= 0 && !chosen.isTrackSelected(bestIdx)) {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(chosen.mediaTrackGroup, bestIdx))
                .build()
        }
    }

    private fun applySmartSubtitleSelection(exo: ExoPlayer, tracks: Tracks) {
        val s = TankStorage.getSettings(this)
        when (s.preferredSubLang) {
            "off" -> {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
            "auto" -> Unit
            else -> {
                val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                var bestGroup: Tracks.Group? = null
                var bestIdx = -1
                var bestScore = Int.MIN_VALUE

                textGroups.forEach { group ->
                    for (i in 0 until group.length) {
                        if (!group.isTrackSupported(i, true)) continue
                        val fmt = group.getTrackFormat(i)
                        if (!matchesLanguage(fmt, s.preferredSubLang)) continue
                        var score = 50
                        val lbl = fmt.label.orEmpty().lowercase()
                        if (!lbl.contains("forced") && !lbl.contains("signs")) score += 20
                        if (!lbl.contains("sdh") && !lbl.contains("cc")) score += 5
                        if ((fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) score += 8
                        if (score > bestScore) {
                            bestScore = score
                            bestGroup = group
                            bestIdx = i
                        }
                    }
                }

                val chosen = bestGroup ?: return
                if (bestIdx >= 0) {
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(chosen.mediaTrackGroup, bestIdx))
                        .build()
                }
            }
        }
    }

    private fun matchesLanguage(fmt: Format, prefCode: String): Boolean {
        val lang = fmt.language.orEmpty().trim().lowercase()
        val label = fmt.label.orEmpty().lowercase()
        val tokens = when (prefCode.lowercase()) {
            "en" -> listOf("en", "eng", "english")
            "ja" -> listOf("ja", "jpn", "jap", "japanese")
            "es" -> listOf("es", "spa", "spanish", "espanol", "español", "latino")
            "fr" -> listOf("fr", "fra", "fre", "french", "français")
            "hi" -> listOf("hi", "hin", "hindi")
            "de" -> listOf("de", "deu", "ger", "german", "deutsch")
            "ar" -> listOf("ar", "ara", "arabic")
            else -> listOf(prefCode.lowercase())
        }
        return tokens.any { tok ->
            lang == tok || lang.startsWith("$tok-") || lang.startsWith("${tok}_") ||
                Regex("\\b${Regex.escape(tok)}\\b").containsMatchIn(label)
        }
    }

    private fun hasExplicitForeignLabel(label: String?, prefCode: String): Boolean {
        val low = label.orEmpty().lowercase()
        if (low.isBlank()) return false
        val foreignWords = mapOf(
            "pl" to Regex("\\b(pol|polish|polski|lektor)\\b"),
            "ru" to Regex("\\b(rus|russian|русский)\\b"),
            "fr" to Regex("\\b(fra|fre|french|français|vff|vfq)\\b"),
            "de" to Regex("\\b(deu|ger|german|deutsch)\\b"),
            "es" to Regex("\\b(spa|spanish|español|latino|castellano)\\b"),
            "it" to Regex("\\b(ita|italian|italiano)\\b"),
            "pt" to Regex("\\b(por|portuguese|dublado)\\b"),
            "hi" to Regex("\\b(hin|hindi)\\b")
        )
        return foreignWords.any { (code, rx) ->
            !code.equals(prefCode, true) && rx.containsMatchIn(low)
        }
    }

    private fun isAudioDescriptionOrCommentary(fmt: Format): Boolean {
        if ((fmt.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) != 0) return true
        if ((fmt.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0) return true
        if ((fmt.roleFlags and C.ROLE_FLAG_COMMENTARY) != 0) return true
        if (fmt.accessibilityChannel != Format.NO_VALUE) return true

        val lang = fmt.language.orEmpty().lowercase()
        if (lang == "qad" || lang == "nar" || lang.endsWith("-ad")) return true

        val lbl = fmt.label.orEmpty().lowercase()
        val adRegex = Regex(
            "\\b(ad|dvs|vi|v\\.i\\.|audio\\s*desc\\w*|video\\s*desc\\w*|descriptive|visual(?:ly)?\\s*impaired|narration|narrator|assistive|commentary|director'?s?\\s*commentary|blind)\\b"
        )
        if (adRegex.containsMatchIn(lbl)) return true
        if ((fmt.roleFlags and C.ROLE_FLAG_SUPPLEMENTARY) != 0 && lbl.contains("desc")) return true
        return false
    }

    private fun findNextCandidateStream(failedIdx: Int): Int? {
        for (i in (failedIdx + 1) until streams.size) {
            if (streams[i].url != null) return i
        }
        return null
    }

    // =========================================================================
    // 0%–200% Software Volume + Lazy DSP (LoudnessEnhancer & Night EQ)
    // =========================================================================

    private fun syncAudioEffects() {
        applySoftwareVolume()
        applyNightModeEq()
    }

    private fun applySoftwareVolume() {
        val vol = appVolumePercent.coerceIn(0, 200)
        val exo = player

        if (vol <= 100) {
            val norm = vol / 100.0
            val gain = if (vol == 0) 0f else norm.pow(1.8).toFloat()
            exo?.volume = gain
            runCatching {
                loudnessEnhancer?.enabled = false
                loudnessEnhancer?.release()
            }
            loudnessEnhancer = null
        } else {
            exo?.volume = 1.0f
            val sid = activeAudioSessionId
            if (sid != C.AUDIO_SESSION_ID_UNSET && sid != 0) {
                runCatching {
                    val enh = loudnessEnhancer ?: LoudnessEnhancer(sid).also { loudnessEnhancer = it }
                    val boostMb = ((vol - 100) * 12).coerceIn(0, 1200)
                    enh.setTargetGain(boostMb)
                    enh.enabled = true
                }
            }
        }
    }

    private fun applyNightModeEq() {
        val nightOn = TankStorage.getSettings(this).nightMode
        if (!nightOn) {
            runCatching {
                equalizer?.enabled = false
                equalizer?.release()
            }
            equalizer = null
            return
        }

        val sid = activeAudioSessionId
        if (sid == C.AUDIO_SESSION_ID_UNSET || sid == 0) return

        runCatching {
            val eq = equalizer ?: Equalizer(0, sid).also { equalizer = it }
            val bands = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            val minLvl = range[0].toInt()
            val maxLvl = range[1].toInt()

            for (i in 0 until bands) {
                val band = i.toShort()
                val freqMhz = eq.getCenterFreq(band)
                val targetMb = when {
                    freqMhz < 250_000 -> -700                   // Cut bass rumble & explosions (-7 dB)
                    freqMhz in 800_000..4_000_000 -> 450        // Lift speech / dialogue (+4.5 dB)
                    freqMhz > 8_000_000 -> -200                 // Soften harsh highs (-2 dB)
                    else -> 0
                }
                eq.setBandLevel(band, targetMb.coerceIn(minLvl, maxLvl).toShort())
            }
            eq.enabled = true
        }
    }

    private fun adjustVolume(deltaPercent: Int) {
        appVolumePercent = (appVolumePercent + deltaPercent).coerceIn(0, 200)
        if (appVolumePercent > 0) preMuteVolume = appVolumePercent
        applySoftwareVolume()
        showVolumeHud()
        if (seekBarVisible) updateSeekBarUi()
    }

    private fun toggleMute() {
        if (appVolumePercent > 0) {
            preMuteVolume = appVolumePercent
            appVolumePercent = 0
        } else {
            appVolumePercent = preMuteVolume.coerceIn(10, 200)
        }
        applySoftwareVolume()
        showVolumeHud()
        if (seekBarVisible) updateSeekBarUi()
    }

    private fun showVolumeHud() {
        val vol = appVolumePercent
        volumeLabel.text = when {
            vol == 0 -> "Muted (0%)"
            vol <= 100 -> "Volume: $vol%"
            else -> "Volume: $vol%  (Boost +${vol - 100}%)"
        }
        volumeBarFill.setBackgroundColor(
            when {
                vol == 0 -> ThemeColors.DANGER
                vol > 100 -> ThemeColors.BADGE_WARN_TEXT
                else -> ThemeColors.ACCENT
            }
        )

        val barMaxPx = UiHelpers.dp(this, 222)
        val fillRatio = (vol / 200f).coerceIn(0f, 1f)
        volumeBarFill.layoutParams = FrameLayout.LayoutParams(
            if (vol == 0) 0 else (barMaxPx * fillRatio).toInt().coerceAtLeast(UiHelpers.dp(this, 5)),
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        volumeHud.visibility = View.VISIBLE
        volumeHideJob?.cancel()
        volumeHideJob = scope.launch {
            delay(1800)
            volumeHud.visibility = View.GONE
            TankStorage.updateSettings(this@PlayerActivity) { it.copy(appVolumePercent = appVolumePercent) }
        }
    }

    // =========================================================================
    // Clean Subtitles (Bold + Vertical Margin + Outline/Shadow) & Aspect Ratio
    // =========================================================================

    private fun applySubtitleStyle() {
        val s = TankStorage.getSettings(this)
        val fg = if (s.subtitleYellow) Color.parseColor("#FFE066") else Color.WHITE
        val bg = if (s.subtitleEdgeStyle == 2) Color.parseColor("#88000000") else Color.TRANSPARENT
        val edgeType = when (s.subtitleEdgeStyle) {
            0 -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
            1 -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
            else -> CaptionStyleCompat.EDGE_TYPE_NONE
        }
        val customFile = TankStorage.getCustomFontFile(this, s.customSubtitleFont)
        val typeface = if (customFile != null) {
            runCatching {
                val base = Typeface.createFromFile(customFile)
                if (s.subtitleBold) Typeface.create(base, Typeface.BOLD) else base
            }.getOrElse { if (s.subtitleBold) Typeface.DEFAULT_BOLD else Typeface.SANS_SERIF }
        } else {
            if (s.subtitleBold) Typeface.DEFAULT_BOLD else Typeface.SANS_SERIF
        }
        val bottomFrac = (s.subtitleBottomPercent.coerceIn(0, 30)) / 100f

        subtitleOverlayView.apply {
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setStyle(
                CaptionStyleCompat(
                    fg,
                    bg,
                    Color.TRANSPARENT,
                    edgeType,
                    Color.BLACK,
                    typeface
                )
            )
            setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, s.subtitleSizeSp)
            setBottomPaddingFraction(bottomFrac)
        }
    }

    private fun applyAspectMode() {
        playerView.resizeMode = when (TankStorage.getSettings(this).aspectMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    // =========================================================================
    // IntroDB / SponsorBlock & Sleep Timer
    // =========================================================================

    private fun fetchSkipSegmentsAsync() {
        val s = TankStorage.getSettings(this)
        scope.launch {
            skipSegments = when {
                isLiveTv -> emptyList()
                contentType == "youtube" && !youtubeVideoId.isNullOrBlank() && s.enableSponsorBlock ->
                    IntroSkipEngine.fetchSponsorBlockSegments(youtubeVideoId!!)
                    contentType != "youtube" && s.enableSkipIntro ->
                    IntroSkipEngine.fetchIntroDbSegments(imdbIdOverride.ifBlank { contentId }, contentType, seasonNum, episodeNum, s.autoSkipIntro)
                else -> emptyList()
            }
        }
    }

    private fun startSkipAndSleepLoop() {
        skipCheckJob?.cancel()
        skipCheckJob = scope.launch {
            while (true) {
                delay(1000L)
                evaluateSkipSegments()
                evaluateSleepTimer()
                evaluateBufferingStall()
                refreshRemoteStateSnapshot()
            }
        }
    }

    private fun evaluateSkipSegments() {
        val exo = player ?: return
        if (isLiveTv || !exo.playWhenReady || skipSegments.isEmpty()) {
            if (skipSegmentBanner.visibility == View.VISIBLE) {
                activeManualSkipSegment = null
                skipSegmentBanner.visibility = View.GONE
            }
            return
        }

        val pos = exo.currentPosition
        val active = skipSegments.firstOrNull { seg ->
            seg.id !in skippedSegmentIds && pos in seg.startMs until (seg.endMs - 1000L)
        }

        if (active == null) {
            activeManualSkipSegment = null
            if (skipSegmentBanner.visibility == View.VISIBLE) {
                skipSegmentBanner.visibility = View.GONE
            }
            return
        }

        if (active.autoSkip) {
            skippedSegmentIds.add(active.id)
            activeManualSkipSegment = null
            skipSegmentBanner.visibility = View.GONE
            exo.seekTo(active.endMs)
            UiHelpers.showQuickToast(this, "⏭ Skipped ${active.label}")
        } else {
            activeManualSkipSegment = active
            skipSegmentBanner.text = "OK  •  ${active.label} ⏭"
            if (skipSegmentBanner.visibility != View.VISIBLE && !quickMenuOpen) {
                nextEpBanner.visibility = View.GONE
                skipSegmentBanner.visibility = View.VISIBLE
            }
        }
    }

    private fun triggerActiveSkipSegment(): Boolean {
        val seg = activeManualSkipSegment ?: return false
        val exo = player ?: return false
        skippedSegmentIds.add(seg.id)
        activeManualSkipSegment = null
        skipSegmentBanner.visibility = View.GONE
        exo.seekTo(seg.endMs)
        UiHelpers.showQuickToast(this, "⏭ ${seg.label}")
        return true
    }

    private fun sleepStatusShort(): String? {
        if (sleepAtEndOfTitle) return "End of Title"
        if (sleepDeadlineMs <= 0L) return null
        val remMin = (((sleepDeadlineMs - System.currentTimeMillis()) + 59_999L) / 60_000L).coerceAtLeast(1L)
        return "${remMin}m"
    }

    private fun evaluateSleepTimer() {
        if (sleepDeadlineMs > 0L && System.currentTimeMillis() >= sleepDeadlineMs) {
            triggerSleepExit("Sleep timer reached — stopping playback")
        }
    }

    private fun evaluateBufferingStall() {
        val exo = player ?: return
        val curBytes = streamBytesReceived
        val bytesFlowing = curBytes > lastCheckedStreamBytes
        lastCheckedStreamBytes = curBytes

        if (!exo.playWhenReady || exo.playbackState != Player.STATE_BUFFERING || !hasRenderedFirstFrame) {
            bufferingStallSec = 0
            lastBufferingPosMs = -1L
            return
        }
        // Grace period after a user seek so ExoPlayer can finish seeking & filling buffer undisturbed
        if (SystemClock.elapsedRealtime() - lastSeekAtMs < 8_000L) {
            bufferingStallSec = 0
            lastBufferingPosMs = exo.bufferedPosition
            return
        }
        val bufPos = exo.bufferedPosition
        val advanced = lastBufferingPosMs >= 0L && (bufPos - lastBufferingPosMs) >= 500L
        if (bytesFlowing || advanced) {
            bufferingStallSec = 0
            lastBufferingPosMs = bufPos
            return
        }
        if (lastBufferingPosMs < 0L) lastBufferingPosMs = bufPos
        bufferingStallSec++

        val thresholdSec = if (isLiveTv) 10 else 12
        if (bufferingStallSec < thresholdSec) return

        bufferingStallSec = 0
        lastBufferingPosMs = -1L

        if (stallReconnectCount < 2) {
            stallReconnectCount++
            val resumeAt = if (isLiveTv) 0L else exo.currentPosition
            lastSeekAtMs = SystemClock.elapsedRealtime()
            UiHelpers.showQuickToast(this, "Stream stalled — reconnecting ($stallReconnectCount/2)...")
            if (!isLiveTv && resumeAt > 0L) exo.seekTo(resumeAt)
            exo.prepare()
            exo.playWhenReady = true
            return
        }

        val curSettings = TankStorage.getSettings(this)
        val nextIdx = if (!isLiveTv) findNextCandidateStream(currentStreamIdx) else null
        if (!isLiveTv && curSettings.autoFailover && failoverAttempts < 3 && nextIdx != null) {
            failoverAttempts++
            stallReconnectCount = 0
            val pos = exo.currentPosition
            val nextS = streams[nextIdx]
            UiHelpers.showQuickToast(
                this,
                "Stream stalled — switching to ${nextS.resolution} ${nextS.codec}...",
                long = true
            )
            startStream(nextIdx, pos)
        } else {
            stallReconnectCount = 0
            UiHelpers.showQuickToast(this, "Stream stalled — press ☰ Menu to switch stream", long = true)
        }
    }

    private fun triggerSleepExit(message: String) {
        sleepDeadlineMs = 0L
        sleepAtEndOfTitle = false
        saveProgressNow(pushToCloud = true)
        player?.pause()
        UiHelpers.showQuickToast(this, message, long = true)
        finish()
    }

    // =========================================================================
    // Scroll & Focus-Preserving Direct-Picker Quick Menu
    // =========================================================================

    private fun openQuickMenu(page: MenuPage = MenuPage.ROOT) {
        quickMenuOpen = true
        openedDirectlyToSubpage = (page != MenuPage.ROOT)
        if (page == MenuPage.CHANNELS) syncChannelMenuToCurrent()
        hideAllHud()
        skipSegmentBanner.visibility = View.GONE
        nextEpBanner.visibility = View.GONE
        quickMenuDrawer.visibility = View.VISIBLE
        renderMenuPage(page, preserveFocusKey = null)
    }

    private fun syncChannelMenuToCurrent() {
        val curCh = liveChannels.getOrNull(currentLiveChannelIdx)
        channelMenuGroup = curCh?.group?.takeIf { it.isNotBlank() } ?: "All Channels"
        val entries = getFilteredChannelMenuEntries()
        val pos = entries.indexOfFirst { it.first == currentLiveChannelIdx }.coerceAtLeast(0)
        channelMenuPage = pos / 50
    }

    private fun getFilteredChannelMenuEntries(): List<Pair<Int, LiveChannel>> {
        val hiddenTags = TankStorage.getSettings(this).hiddenLiveQualityTags
        val base = when (channelMenuGroup) {
            "All Channels" -> liveChannels.mapIndexed { idx, ch -> idx to ch }
            "⭐ Favorites" -> {
                val favs = TankStorage.getFavoriteChannels(this)
                liveChannels.mapIndexedNotNull { idx, ch -> if (ch.channelKey in favs) idx to ch else null }
            }
            "🕘 Recent" -> {
                val recents = TankStorage.getRecentChannels(this)
                val byKey = liveChannels.mapIndexed { idx, ch -> ch.channelKey to (idx to ch) }.toMap()
                recents.mapNotNull { byKey[it] }
            }
            else -> liveChannels.mapIndexedNotNull { idx, ch -> if (ch.group == channelMenuGroup) idx to ch else null }
        }
        return if (hiddenTags.isEmpty()) base else base.filter { (idx, ch) ->
            idx == currentLiveChannelIdx || !MediaClassifier.matchesHiddenLiveQualityTags(ch.name, ch.group, ch.url, hiddenTags)
        }
    }

    private fun closeQuickMenu() {
        quickMenuOpen = false
        openedDirectlyToSubpage = false
        openedForAnimeAudioPrompt = false
        quickMenuDrawer.visibility = View.GONE
    }

    private fun renderMenuPage(page: MenuPage, preserveFocusKey: String? = null) {
        val isSamePageRefresh = (page == currentMenuPage && preserveFocusKey != null)
        val savedScrollY = if (isSamePageRefresh) quickMenuScroll.scrollY else 0

        if (page == MenuPage.ROOT) openedDirectlyToSubpage = false
        currentMenuPage = page
        quickMenuContent.removeAllViews()

        val focusKeyMap = HashMap<String, View>()
        var defaultFocus: View? = null

        fun addHeader(title: String) {
            quickMenuContent.addView(TextView(this).apply {
                text = title
                setTextColor(ThemeColors.ACCENT)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, 0, UiHelpers.dp(context, 10))
            })
        }

        fun addSection(label: String) {
            quickMenuContent.addView(TextView(this).apply {
                text = label
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(UiHelpers.dp(context, 2), UiHelpers.dp(context, 10), 0, UiHelpers.dp(context, 5))
            })
        }

        fun addBtn(
            key: String,
            label: String,
            highlight: Boolean = false,
            preferFocus: Boolean = false,
            onClick: () -> Unit
        ): Button {
            val btn = Button(this).apply {
                text = label
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(if (highlight) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
                textSize = 12.5f
                background = UiHelpers.focusableBg(
                    context,
                    normalColor = if (highlight) ThemeColors.ACCENT_DIM else ThemeColors.BG_SURFACE
                )
                isFocusable = true
                val h = UiHelpers.dp(context, 12)
                val v = UiHelpers.dp(context, 9)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(context, 6) }
                setOnClickListener { onClick() }
            }
            quickMenuContent.addView(btn)
            focusKeyMap[key] = btn
            if (preferFocus || defaultFocus == null) defaultFocus = btn
            return btn
        }

        val s = TankStorage.getSettings(this)

        when (page) {
            MenuPage.ROOT -> {
                addHeader("Player Menu")
                addBtn("root_vol", "Volume & Boost  ($appVolumePercent%)  ▸", preferFocus = true) {
                    renderMenuPage(MenuPage.VOLUME)
                }
                addBtn(
                    "root_night",
                    "Night / Dialogue EQ: ${if (s.nightMode) "ON" else "OFF"}",
                    highlight = s.nightMode
                ) {
                    TankStorage.updateSettings(this) { it.copy(nightMode = !it.nightMode) }
                    applyNightModeEq()
                    renderMenuPage(MenuPage.ROOT, preserveFocusKey = "root_night")
                }
                if (!isLiveTv) {
                    addBtn("root_subs", "Subtitles & Sync  ▸") {
                        renderMenuPage(MenuPage.SUBTITLES)
                    }
                    val edgeShort = when (s.subtitleEdgeStyle) {
                        0 -> "Outline"
                        1 -> "Shadow"
                        else -> "Box"
                    }
                    addBtn("root_substyle", "Subtitle Style  (${s.subtitleSizeSp.toInt()}sp • $edgeShort)  ▸") {
                        renderMenuPage(MenuPage.SUBTITLE_STYLE)
                    }
                }
                addBtn("root_audio", "Audio Tracks  ▸") { renderMenuPage(MenuPage.AUDIO) }
                val aspectLabel = when (s.aspectMode) {
                    1 -> "Zoom"
                    2 -> "Fill"
                    else -> "Fit"
                }
                addBtn("root_aspect", "Aspect Ratio  ($aspectLabel)  ▸") { renderMenuPage(MenuPage.ASPECT) }
                if (!isLiveTv) {
                    addBtn("root_speed", "Playback Speed  (${currentSpeed}x)  ▸") { renderMenuPage(MenuPage.SPEED) }
                }
                if (isLiveTv) {
                    val curCh = liveChannels.getOrNull(currentLiveChannelIdx)
                    if (curCh != null) {
                        val isFav = curCh.channelKey in TankStorage.getFavoriteChannels(this)
                        addBtn(
                            "root_live_fav",
                            if (isFav) "★ Remove Channel from Favorites" else "☆ Add Channel to Favorites",
                            highlight = isFav
                        ) {
                            toggleCurrentLiveFavorite()
                            renderMenuPage(MenuPage.ROOT, preserveFocusKey = "root_live_fav")
                        }
                    }
                    if (liveChannels.size > 1) {
                        addBtn("root_channels", "Switch Channel  (${currentLiveChannelIdx + 1}/${liveChannels.size})  ▸") {
                            syncChannelMenuToCurrent()
                            renderMenuPage(MenuPage.CHANNELS)
                        }
                    }
                }
                if (streams.size > 1) {
                    addBtn("root_streams", "Switch Stream  (${currentStreamIdx + 1}/${streams.size})  ▸") {
                        renderMenuPage(MenuPage.STREAMS)
                    }
                }
                if (relatedYouTubeVideos.isNotEmpty()) {
                    addBtn("root_related_yt", "Related YouTube Videos (${relatedYouTubeVideos.size})  ▸") {
                        renderMenuPage(MenuPage.RELATED_YT)
                    }
                }
                val sleepTag = sleepStatusShort() ?: "Off"
                addBtn("root_sleep", "Sleep Timer  ($sleepTag)  ▸", highlight = sleepTag != "Off") {
                    renderMenuPage(MenuPage.SLEEP_TIMER)
                }
                addBtn(
                    "root_stats",
                    "Stream Stats Overlay: ${if (showStats) "ON" else "OFF"}",
                    highlight = showStats
                ) {
                    showStats = !showStats
                    statsOverlay.visibility = if (showStats) View.VISIBLE else View.GONE
                    updateStatsOverlay()
                    renderMenuPage(MenuPage.ROOT, preserveFocusKey = "root_stats")
                }
                addBtn("root_ext", "Open in External Player") {
                    val url = streams.getOrNull(currentStreamIdx)?.url ?: return@addBtn
                    saveProgressNow(pushToCloud = true)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.parse(url), "video/*")
                        putExtra("title", displayTitle)
                    }
                    runCatching { startActivity(intent) }.onFailure {
                        UiHelpers.showQuickToast(this, "No external player installed")
                    }
                    closeQuickMenu()
                }
                addBtn("root_close", "Close Menu") { closeQuickMenu() }
            }

            MenuPage.VOLUME -> {
                addHeader("Volume & Audio")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                addSection("Current Volume: $appVolumePercent%  (0–100% Soft, 105–200% Boost)")
                addBtn("vol_up5", "+5%  Louder", preferFocus = true) {
                    adjustVolume(+5)
                    renderMenuPage(MenuPage.VOLUME, preserveFocusKey = "vol_up5")
                }
                addBtn("vol_dn5", "-5%  Quieter") {
                    adjustVolume(-5)
                    renderMenuPage(MenuPage.VOLUME, preserveFocusKey = "vol_dn5")
                }
                addBtn("vol_up15", "+15%  Boost Jump") {
                    adjustVolume(+15)
                    renderMenuPage(MenuPage.VOLUME, preserveFocusKey = "vol_up15")
                }
                addBtn("vol_dn15", "-15%  Quick Drop") {
                    adjustVolume(-15)
                    renderMenuPage(MenuPage.VOLUME, preserveFocusKey = "vol_dn15")
                }
                addSection("Presets")
                listOf(25, 50, 75, 100, 140, 180).forEach { preset ->
                    val label = if (preset > 100) "$preset%  (Boost +${preset - 100}%)" else "$preset%"
                    val key = "vol_preset_$preset"
                    addBtn(key, if (appVolumePercent == preset) "✓ $label" else label, highlight = appVolumePercent == preset) {
                        appVolumePercent = preset
                        preMuteVolume = preset
                        applySoftwareVolume()
                        showVolumeHud()
                        renderMenuPage(MenuPage.VOLUME, preserveFocusKey = key)
                    }
                }
                addBtn("vol_mute", if (appVolumePercent == 0) "Unmute" else "Mute (0%)") {
                    toggleMute()
                    renderMenuPage(MenuPage.VOLUME, preserveFocusKey = "vol_mute")
                }
                addSection("Equalizer")
                addBtn(
                    "vol_night",
                    "Night / Dialogue EQ: ${if (s.nightMode) "ON  (-7dB Bass, +4.5dB Voice)" else "OFF"}",
                    highlight = s.nightMode
                ) {
                    TankStorage.updateSettings(this) { it.copy(nightMode = !it.nightMode) }
                    applyNightModeEq()
                    renderMenuPage(MenuPage.VOLUME, preserveFocusKey = "vol_night")
                }
            }

            MenuPage.SUBTITLE_STYLE -> {
                addHeader("Subtitle Appearance")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                addSection("Font Size")
                listOf(14f, 16f, 18f, 20f, 22f, 24f, 28f).forEach { sz ->
                    val sel = s.subtitleSizeSp.toInt() == sz.toInt()
                    val key = "sub_sz_${sz.toInt()}"
                    addBtn(key, if (sel) "✓ ${sz.toInt()}sp" else "${sz.toInt()}sp", highlight = sel, preferFocus = sel) {
                        TankStorage.updateSettings(this) { it.copy(subtitleSizeSp = sz) }
                        applySubtitleStyle()
                        renderMenuPage(MenuPage.SUBTITLE_STYLE, preserveFocusKey = key)
                    }
                }
                val customFonts = TankStorage.listCustomFonts(this)
                if (customFonts.isNotEmpty()) {
                    addSection("Subtitle Font")
                    val allFonts = listOf("") + customFonts
                    allFonts.forEach { fname ->
                        val sel = s.customSubtitleFont == fname
                        val lbl = fname.ifBlank { "System Default" }
                        val key = "sub_font_${fname.hashCode()}"
                        addBtn(key, if (sel) "✓ $lbl" else lbl, highlight = sel) {
                            TankStorage.updateSettings(this) { it.copy(customSubtitleFont = fname) }
                            applySubtitleStyle()
                            renderMenuPage(MenuPage.SUBTITLE_STYLE, preserveFocusKey = key)
                        }
                    }
                }
                addSection("Weight & Bottom Offset (${s.subtitleBottomPercent}%)")
                addBtn("sub_bold", "Bold Captions: ${if (s.subtitleBold) "ON" else "OFF"}", highlight = s.subtitleBold) {
                    TankStorage.updateSettings(this) { it.copy(subtitleBold = !it.subtitleBold) }
                    applySubtitleStyle()
                    renderMenuPage(MenuPage.SUBTITLE_STYLE, preserveFocusKey = "sub_bold")
                }
                addBtn("sub_pos_up", "▲ Raise Subtitles (+1% → ${(s.subtitleBottomPercent + 1).coerceAtMost(30)}%)") {
                    TankStorage.updateSettings(this) { it.copy(subtitleBottomPercent = (it.subtitleBottomPercent + 1).coerceAtMost(30)) }
                    applySubtitleStyle()
                    renderMenuPage(MenuPage.SUBTITLE_STYLE, preserveFocusKey = "sub_pos_up")
                }
                addBtn("sub_pos_dn", "▼ Lower Subtitles (-1% → ${(s.subtitleBottomPercent - 1).coerceAtLeast(0)}%)") {
                    TankStorage.updateSettings(this) { it.copy(subtitleBottomPercent = (it.subtitleBottomPercent - 1).coerceAtLeast(0)) }
                    applySubtitleStyle()
                    renderMenuPage(MenuPage.SUBTITLE_STYLE, preserveFocusKey = "sub_pos_dn")
                }
                listOf(0, 2, 4, 8, 14, 20).forEach { pct ->
                    val sel = s.subtitleBottomPercent == pct
                    val key = "sub_pos_pct_$pct"
                    addBtn(key, if (sel) "✓ Position: $pct%" else "Position: $pct%", highlight = sel) {
                        TankStorage.updateSettings(this) { it.copy(subtitleBottomPercent = pct) }
                        applySubtitleStyle()
                        renderMenuPage(MenuPage.SUBTITLE_STYLE, preserveFocusKey = key)
                    }
                }
                addSection("Text Color")
                addBtn("sub_col_w", if (!s.subtitleYellow) "✓ Crisp White" else "Crisp White", highlight = !s.subtitleYellow) {
                    TankStorage.updateSettings(this) { it.copy(subtitleYellow = false) }
                    applySubtitleStyle()
                    renderMenuPage(MenuPage.SUBTITLE_STYLE, preserveFocusKey = "sub_col_w")
                }
                addBtn("sub_col_y", if (s.subtitleYellow) "✓ Cinema Yellow" else "Cinema Yellow", highlight = s.subtitleYellow) {
                    TankStorage.updateSettings(this) { it.copy(subtitleYellow = true) }
                    applySubtitleStyle()
                    renderMenuPage(MenuPage.SUBTITLE_STYLE, preserveFocusKey = "sub_col_y")
                }
                addSection("Edge & Background")
                listOf(
                    0 to "Crisp Outline (No Box)",
                    1 to "Drop Shadow (No Box)",
                    2 to "Subtle Translucent Box"
                ).forEach { (styleId, label) ->
                    val sel = s.subtitleEdgeStyle == styleId
                    val key = "sub_edge_$styleId"
                    addBtn(key, if (sel) "✓ $label" else label, highlight = sel) {
                        TankStorage.updateSettings(this) { it.copy(subtitleEdgeStyle = styleId) }
                        applySubtitleStyle()
                        renderMenuPage(MenuPage.SUBTITLE_STYLE, preserveFocusKey = key)
                    }
                }
            }

            MenuPage.ASPECT -> {
                addHeader("Aspect Ratio")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                listOf(
                    0 to "Fit (Original Ratio)",
                    1 to "Zoom (Crop Black Bars)",
                    2 to "Fill (Stretch to Screen)"
                ).forEach { (mode, label) ->
                    val sel = s.aspectMode == mode
                    val key = "aspect_$mode"
                    addBtn(key, if (sel) "✓ $label" else label, highlight = sel, preferFocus = sel) {
                        TankStorage.updateSettings(this) { it.copy(aspectMode = mode) }
                        applyAspectMode()
                        renderMenuPage(MenuPage.ASPECT, preserveFocusKey = key)
                    }
                }
            }

            MenuPage.SPEED -> {
                addHeader("Playback Speed")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f).forEach { spd ->
                    val sel = currentSpeed == spd
                    val label = if (spd == 1.0f) "1.0x  (Normal)" else "${spd}x"
                    val key = "spd_$spd"
                    addBtn(key, if (sel) "✓ $label" else label, highlight = sel, preferFocus = sel) {
                        currentSpeed = spd
                        player?.setPlaybackParameters(PlaybackParameters(spd))
                        renderMenuPage(MenuPage.SPEED, preserveFocusKey = key)
                    }
                }
            }

            MenuPage.SLEEP_TIMER -> {
                addHeader("Sleep Timer")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                val activeOff = !sleepAtEndOfTitle && sleepDeadlineMs <= 0L
                addBtn("sleep_off", if (activeOff) "✓ Off" else "Off", highlight = activeOff, preferFocus = activeOff) {
                    sleepDeadlineMs = 0L
                    sleepAtEndOfTitle = false
                    UiHelpers.showQuickToast(this, "Sleep timer off")
                    renderMenuPage(MenuPage.SLEEP_TIMER, preserveFocusKey = "sleep_off")
                }
                listOf(15, 30, 45, 60, 90).forEach { mins ->
                    val key = "sleep_$mins"
                    addBtn(key, "$mins minutes") {
                        sleepAtEndOfTitle = false
                        sleepDeadlineMs = System.currentTimeMillis() + (mins * 60_000L)
                        UiHelpers.showQuickToast(this, "Sleep timer set for $mins minutes")
                        renderMenuPage(MenuPage.SLEEP_TIMER, preserveFocusKey = key)
                    }
                }
                if (!isLiveTv) {
                    addBtn(
                        "sleep_end",
                        if (sleepAtEndOfTitle) "✓ End of Current Title" else "End of Current Title",
                        highlight = sleepAtEndOfTitle
                    ) {
                        sleepDeadlineMs = 0L
                        sleepAtEndOfTitle = true
                        UiHelpers.showQuickToast(this, "Sleep timer set for end of title")
                        renderMenuPage(MenuPage.SLEEP_TIMER, preserveFocusKey = "sleep_end")
                    }
                }
            }

            MenuPage.AUDIO -> {
                addHeader("Audio & Sync")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }

                addSection("Live Audio Sync Offset: ${formatAudioOffsetMs(audioOffsetMs)}")
                addBtn("aud_off_m100", "-100 ms  (Audio Late / Bluetooth)") {
                    audioOffsetMs = (audioOffsetMs - 100).coerceIn(-1000, 1000)
                    renderMenuPage(MenuPage.AUDIO, preserveFocusKey = "aud_off_m100")
                }
                addBtn("aud_off_m25", "-25 ms  (Fine Bluetooth Sync)") {
                    audioOffsetMs = (audioOffsetMs - 25).coerceIn(-1000, 1000)
                    renderMenuPage(MenuPage.AUDIO, preserveFocusKey = "aud_off_m25")
                }
                addBtn("aud_off_p25", "+25 ms  (Audio Early)") {
                    audioOffsetMs = (audioOffsetMs + 25).coerceIn(-1000, 1000)
                    renderMenuPage(MenuPage.AUDIO, preserveFocusKey = "aud_off_p25")
                }
                addBtn("aud_off_p100", "+100 ms  (Audio Early)") {
                    audioOffsetMs = (audioOffsetMs + 100).coerceIn(-1000, 1000)
                    renderMenuPage(MenuPage.AUDIO, preserveFocusKey = "aud_off_p100")
                }
                if (audioOffsetMs != 0) {
                    addBtn("aud_off_reset", "Reset Audio Offset (0 ms)") {
                        audioOffsetMs = 0
                        renderMenuPage(MenuPage.AUDIO, preserveFocusKey = "aud_off_reset")
                    }
                }
                val savedDefOff = s.audioOffsetMs
                if (audioOffsetMs != savedDefOff) {
                    addBtn("aud_off_save", "Save ${audioOffsetMs} ms as Default (All Streams)", highlight = true) {
                        TankStorage.updateSettings(this) { it.copy(audioOffsetMs = audioOffsetMs) }
                        UiHelpers.showQuickToast(this, "Saved default audio offset: ${audioOffsetMs} ms")
                        renderMenuPage(MenuPage.AUDIO, preserveFocusKey = "aud_off_save")
                    }
                }

                addSection("Audio Tracks")
                val exo = player
                val groups = exo?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_AUDIO }.orEmpty()
                if (exo == null || groups.isEmpty()) {
                    addSection("No selectable audio tracks.")
                } else {
                    groups.forEachIndexed { gIdx, group ->
                        for (i in 0 until group.length) {
                            val fmt = group.getTrackFormat(i)
                            val selected = group.isTrackSelected(i)
                            val isAd = isAudioDescriptionOrCommentary(fmt)
                            val langName = UiHelpers.languageDisplayName(fmt.language)
                            val chLabel = when (fmt.channelCount) {
                                6 -> "5.1ch"
                                8 -> "7.1ch"
                                2 -> "2.0ch"
                                1 -> "Mono"
                                else -> if (fmt.channelCount > 0) "${fmt.channelCount}ch" else ""
                            }
                            val label = buildList {
                                val titlePart = fmt.label?.takeIf { it.isNotBlank() && !it.equals(langName, true) }
                                add(if (titlePart != null) "$langName ($titlePart)" else langName)
                                if (chLabel.isNotBlank()) add(chLabel)
                                fmt.sampleMimeType?.substringAfter("/")?.uppercase()?.let { add(it) }
                                if (isAd) add("[AD]")
                                if ((fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) add("[Default]")
                            }.joinToString(" • ")

                            val key = "aud_${gIdx}_$i"
                            addBtn(key, if (selected) "✓ $label" else label, highlight = selected, preferFocus = selected) {
                                userManuallyPickedAudio = true
                                if (isAnimeTitle) {
                                    val pickedLang = fmt.language.orEmpty().trim().lowercase()
                                        .substringBefore("-").substringBefore("_")
                                    if (pickedLang.isNotBlank() && pickedLang != "und") {
                                        sessionAnimeAudioLang = pickedLang
                                    }
                                }
                                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                                    .build()
                                if (openedForAnimeAudioPrompt) {
                                    UiHelpers.showQuickToast(this, "Audio: $langName")
                                    closeQuickMenu()
                                } else {
                                    scope.launch {
                                        delay(120)
                                        if (quickMenuOpen && currentMenuPage == MenuPage.AUDIO) {
                                            renderMenuPage(MenuPage.AUDIO, preserveFocusKey = key)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            MenuPage.SUBTITLES -> {
                addHeader("Subtitles & Sync")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                addBtn("sub_style_link", "Subtitle Size & Position (${s.subtitleBottomPercent}%)  ▸") {
                    renderMenuPage(MenuPage.SUBTITLE_STYLE)
                }
                addBtn("sub_audio_sync_link", "Audio Sync Offset (${formatAudioOffsetMs(audioOffsetMs)})  ▸", highlight = audioOffsetMs != 0) {
                    renderMenuPage(MenuPage.AUDIO)
                }

                // Real-time debounced external subtitle timing + "Sync by Ear"
                if (activeExternalSub == null) {
                    addSection("Subtitle Shift: Pick an Addon/YouTube subtitle below to shift caption timing (or use Audio Sync Offset above for embedded tracks)")
                } else {
                    addSection("External Subtitle Timing: ${formatOffsetSec(subtitleOffsetMs)}")
                    addBtn("sync_minus", "-0.25s  (Show Earlier)") {
                        subtitleOffsetMs = (subtitleOffsetMs - 250L).coerceAtLeast(-15_000L)
                        scheduleExternalSubtitleShiftReload()
                        renderMenuPage(MenuPage.SUBTITLES, preserveFocusKey = "sync_minus")
                    }
                    addBtn("sync_plus", "+0.25s  (Show Later)") {
                        subtitleOffsetMs = (subtitleOffsetMs + 250L).coerceAtMost(15_000L)
                        scheduleExternalSubtitleShiftReload()
                        renderMenuPage(MenuPage.SUBTITLES, preserveFocusKey = "sync_plus")
                    }
                    val heardLabel = if (syncEarHeardMs >= 0L) "👂 Heard Line ✓ (Tap Saw Text next)" else "👂 Sync by Ear: Mark Heard Line"
                    addBtn("sync_heard", heardLabel, highlight = syncEarHeardMs >= 0L) {
                        val pos = player?.currentPosition ?: return@addBtn
                        syncEarHeardMs = pos
                        if (syncEarSawMs >= 0L) {
                            applySyncByEarDelta()
                        } else {
                            UiHelpers.showQuickToast(this, "Marked Heard — now tap 'Saw Text' when caption appears")
                        }
                        renderMenuPage(MenuPage.SUBTITLES, preserveFocusKey = "sync_saw")
                    }
                    val sawLabel = if (syncEarSawMs >= 0L) "👁 Saw Text ✓ (Tap Heard Line next)" else "👁 Sync by Ear: Mark Saw Text"
                    addBtn("sync_saw", sawLabel, highlight = syncEarSawMs >= 0L) {
                        val pos = player?.currentPosition ?: return@addBtn
                        syncEarSawMs = pos
                        if (syncEarHeardMs >= 0L) {
                            applySyncByEarDelta()
                        } else {
                            UiHelpers.showQuickToast(this, "Marked Saw — now tap 'Heard Line' when actor speaks")
                        }
                        renderMenuPage(MenuPage.SUBTITLES, preserveFocusKey = "sync_heard")
                    }
                    if (subtitleOffsetMs != 0L) {
                        addBtn("sync_reset", "Reset Timing (0.00s)") {
                            subtitleOffsetMs = 0L
                            syncEarHeardMs = -1L
                            syncEarSawMs = -1L
                            scheduleExternalSubtitleShiftReload()
                            renderMenuPage(MenuPage.SUBTITLES, preserveFocusKey = "sync_reset")
                        }
                    }
                }

                val exo = player
                if (exo != null) {
                    val subsDisabled = exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
                    addBtn(
                        "sub_off",
                        if (subsDisabled) "✓ Off (Disabled)" else "Off (Disable Subtitles)",
                        highlight = subsDisabled,
                        preferFocus = subsDisabled
                    ) {
                        activeExternalSub = null
                        subtitleOffsetMs = 0L
                        subtitleShiftDebounceJob?.cancel()
                        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                            .build()
                        renderMenuPage(MenuPage.SUBTITLES, preserveFocusKey = "sub_off")
                    }

                    val groups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                    if (groups.isNotEmpty()) {
                        addSection("Embedded Tracks")
                        groups.forEachIndexed { gIdx, group ->
                            for (i in 0 until group.length) {
                                val fmt = group.getTrackFormat(i)
                                val selected = group.isTrackSelected(i) && !subsDisabled && activeExternalSub == null
                                val langName = UiHelpers.languageDisplayName(fmt.language)
                                val extra = fmt.label?.takeIf { it.isNotBlank() && !it.equals(langName, true) }
                                val label = if (extra != null) "$langName • $extra" else langName
                                val key = "sub_emb_${gIdx}_$i"
                                addBtn(key, if (selected) "✓ $label" else label, highlight = selected, preferFocus = selected) {
                                    activeExternalSub = null
                                    subtitleOffsetMs = 0L
                                    subtitleShiftDebounceJob?.cancel()
                                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                                        .build()
                                    scope.launch {
                                        delay(120)
                                        if (quickMenuOpen && currentMenuPage == MenuPage.SUBTITLES) {
                                            renderMenuPage(MenuPage.SUBTITLES, preserveFocusKey = key)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (externalSubs.isNotEmpty()) {
                        addSection("Addon / YouTube Subtitles (${externalSubs.size})")
                        externalSubs.take(14).forEachIndexed { idx, sub ->
                            val active = activeExternalSub?.url == sub.url && !subsDisabled
                            val label = "🌐 ${UiHelpers.languageDisplayName(sub.lang)} • ${sub.addonName}"
                            val key = "sub_ext_$idx"
                            addBtn(key, if (active) "✓ $label" else label, highlight = active, preferFocus = active) {
                                val curPos = exo.currentPosition
                                val curStream = streams.getOrNull(currentStreamIdx) ?: return@addBtn
                                activeExternalSub = sub
                                subtitleOffsetMs = 0L
                                subtitleShiftDebounceJob?.cancel()
                                autoSubApplied = true
                                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .build()
                                applyMediaSourceForStream(exo, curStream, externalSub = sub)
                                exo.seekTo(curPos)
                                exo.prepare()
                                exo.playWhenReady = true
                                UiHelpers.showQuickToast(this, "Loaded ${sub.lang} subtitles")
                                renderMenuPage(MenuPage.SUBTITLES, preserveFocusKey = key)
                            }
                        }
                    }
                }
            }

            MenuPage.STREAMS -> {
                addHeader("Switch Stream")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                val curPos = if (isLiveTv) 0L else (player?.currentPosition ?: 0L)
                streams.forEachIndexed { idx, st ->
                    val active = idx == currentStreamIdx
                    val tag = if (st.tankFriendly) "✓" else "⚠"
                    val langTag = if (st.languageBadge.isNotBlank()) "[${st.languageBadge}] " else ""
                    val label = "$tag $langTag${st.resolution} ${st.codec} — ${st.title}".trim()
                    addBtn("stream_$idx", label.take(66), highlight = active, preferFocus = active) {
                        closeQuickMenu()
                        startStream(idx, curPos)
                    }
                }
            }

            MenuPage.CHANNELS -> {
                val entries = getFilteredChannelMenuEntries()
                val pageSize = 50
                val totalPages = ((entries.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                val safePage = channelMenuPage.coerceIn(0, totalPages - 1)
                channelMenuPage = safePage
                val startIdx = safePage * pageSize
                val pageItems = entries.drop(startIdx).take(pageSize)

                addHeader("Channels (${entries.size}) • Pg ${safePage + 1}/$totalPages")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                liveChannels.getOrNull(currentLiveChannelIdx)?.let { curCh ->
                    val isFav = curCh.channelKey in TankStorage.getFavoriteChannels(this)
                    addBtn(
                        "ch_cur_fav",
                        if (isFav) "★ Favorited: ${curCh.name.take(24)} (Remove)" else "☆ Favorite: ${curCh.name.take(24)}",
                        highlight = isFav
                    ) {
                        toggleCurrentLiveFavorite()
                        renderMenuPage(MenuPage.CHANNELS, preserveFocusKey = "ch_cur_fav")
                    }
                }
                addBtn("ch_group", "Group: ${channelMenuGroup.take(26)}  ▾") {
                    val favs = TankStorage.getFavoriteChannels(this)
                    val recents = TankStorage.getRecentChannels(this)
                    val groups = buildList {
                        if (favs.isNotEmpty()) add("⭐ Favorites")
                        if (recents.isNotEmpty()) add("🕘 Recent")
                        add("All Channels")
                        addAll(liveChannels.map { it.group }.distinct().sorted())
                    }
                    val curIdx = groups.indexOf(channelMenuGroup).coerceAtLeast(0)
                    UiHelpers.showTvPickerDialog(
                        this,
                        "Select Channel Group (${groups.size})",
                        groups,
                        curIdx,
                        null
                    ) { picked ->
                        channelMenuGroup = groups[picked]
                        channelMenuPage = 0
                        renderMenuPage(MenuPage.CHANNELS, preserveFocusKey = "ch_group")
                    }
                }

                if (safePage > 0) {
                    addBtn("ch_prev_pg", "◀ Previous $pageSize Channels") {
                        channelMenuPage = safePage - 1
                        renderMenuPage(MenuPage.CHANNELS)
                    }
                }
                if (safePage + 1 < totalPages) {
                    addBtn("ch_next_pg", "Next $pageSize Channels ▶") {
                        channelMenuPage = safePage + 1
                        renderMenuPage(MenuPage.CHANNELS)
                    }
                }

                pageItems.forEach { (realIdx, ch) ->
                    val active = realIdx == currentLiveChannelIdx
                    val nowTitle = LiveTvEngine.getNowNext(ch).now?.title
                    val baseLabel = if (!nowTitle.isNullOrBlank()) "${ch.name}  —  $nowTitle" else ch.name
                    val label = if (active) "✓ $baseLabel" else baseLabel
                    addBtn("ch_$realIdx", label.take(62), highlight = active, preferFocus = active) {
                        closeQuickMenu()
                        switchLiveChannel(realIdx)
                    }
                }

                if (safePage + 1 < totalPages) {
                    addBtn("ch_next_pg_bottom", "Next $pageSize Channels (Page ${safePage + 2}/$totalPages) ▶") {
                        channelMenuPage = safePage + 1
                        renderMenuPage(MenuPage.CHANNELS)
                    }
                }
            }

            MenuPage.RELATED_YT -> {
                addHeader("Related YouTube Videos")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                relatedYouTubeVideos.forEachIndexed { idx, video ->
                    val dur = if (video.isLive) "LIVE" else UiHelpers.formatDurationSec(video.durationSec)
                    val label = "${video.title.take(46)}  [$dur]"
                    addBtn("rel_yt_$idx", label, preferFocus = idx == 0) {
                        closeQuickMenu()
                        switchToRelatedYouTube(video)
                    }
                }
            }
        }

        val targetView = preserveFocusKey?.let { focusKeyMap[it] } ?: defaultFocus
        quickMenuScroll.post {
            if (isSamePageRefresh) {
                quickMenuScroll.scrollTo(0, savedScrollY)
            } else {
                quickMenuScroll.scrollTo(0, 0)
            }
            targetView?.requestFocus()
        }
    }

    private fun switchLiveChannel(idx: Int) {
        val ch = liveChannels.getOrNull(idx) ?: return
        currentLiveChannelIdx = idx
        contentId = "livetv_${ch.channelKey.hashCode()}"
        contentName = ch.name
        val nowTitle = LiveTvEngine.getNowNext(ch).now?.title
        displayTitle = if (!nowTitle.isNullOrBlank()) "LIVE  •  ${ch.name}  —  $nowTitle" else "LIVE  •  ${ch.name}"
        titleText.text = displayTitle
        TankStorage.recordRecentChannel(this, ch.channelKey)
        val toastText = if (!nowTitle.isNullOrBlank()) {
            "LIVE (${idx + 1}/${liveChannels.size}): ${ch.name} — $nowTitle"
        } else {
            "LIVE (${idx + 1}/${liveChannels.size}): ${ch.name}"
        }
        UiHelpers.showQuickToast(this, toastText)

        if (ch.url.startsWith("http", ignoreCase = true)) {
            streams = listOf(StreamItem("Live TV", ch.name, ch.url, null, ch.headers, resolution = "LIVE"))
            updateTopBarVisibility()
            startStream(0, 0L)
        } else if (!ch.addonChannelId.isNullOrBlank()) {
            scope.launch {
                val resolved = AddonEngine.fetchStreams(
                    this@PlayerActivity,
                    ch.addonType ?: "tv",
                    ch.addonChannelId
                ).filter { !it.url.isNullOrBlank() }
                if (resolved.isEmpty()) {
                    UiHelpers.showQuickToast(this@PlayerActivity, "No stream for ${ch.name}", long = true)
                } else {
                    streams = resolved
                    updateTopBarVisibility()
                    startStream(0, 0L)
                }
            }
        }
    }

    private fun switchToRelatedYouTube(video: YouTubeVideoItem) {
        TankStorage.recordYouTubeHistory(this, video)
        player?.pause()
        showYouTubeLoadingSplash(video.title, video.thumbnailUrl)
        pendingYoutubeResolveJob?.cancel()
        pendingYoutubeResolveJob = scope.launch {
            var resolved = YouTubeStreamPrefetcher.getOrResolve(this@PlayerActivity, video.videoId)
            if (resolved.streams.isEmpty()) {
                // One automatic fresh native retry on transient extraction hiccups
                resolved = YouTubeEngine.resolvePlayback(this@PlayerActivity, video.videoId)
            }

            if (resolved.streams.isEmpty()) {
                ytLoadingOverlay.visibility = View.GONE
                UiHelpers.showQuickToast(this@PlayerActivity, "Could not load video: ${resolved.error ?: "unavailable"}", long = true)
                return@launch
            }
            contentId = "yt_${resolved.videoId}"
            contentType = "youtube"
            contentName = resolved.title
            displayTitle = resolved.title
            isLiveTv = resolved.isLive
            youtubeVideoId = resolved.videoId
            streams = resolved.streams
            externalSubs = resolved.subtitles
            relatedYouTubeVideos = resolved.relatedVideos
            skipSegments = emptyList()
            skippedSegmentIds.clear()
            activeManualSkipSegment = null
            skipSegmentBanner.visibility = View.GONE

            titleText.text = displayTitle
            updateHintText()
            updateTopBarVisibility()
            fetchSkipSegmentsAsync()
            startStream(0, 0L)
        }
    }

    // =========================================================================
    // Symmetric Remote Key Routing (Instant ▲▼ Volume, Live ◀▶ Channel Zap)
    // =========================================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode

        // Symmetrically consume ACTION_UP for every key we handled on ACTION_DOWN
        if (event.action == KeyEvent.ACTION_UP) {
            if (code == KeyEvent.KEYCODE_MENU && consumedDownKeys.remove(code)) {
                if (!menuLongPressTriggered) {
                    if (quickMenuOpen) closeQuickMenu() else openQuickMenu(MenuPage.ROOT)
                }
                menuLongPressTriggered = false
                return true
            }
            if (consumedDownKeys.remove(code)) return true
            return super.dispatchKeyEvent(event)
        }

        if (event.action != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event)
        }

        fun consume(block: () -> Unit): Boolean {
            consumedDownKeys.add(code)
            block()
            return true
        }

        // Physical Volume / Mute / Menu keys (Short-press ☰ = Menu, Hold ☰ = Mute/Unmute)
        when (code) {
            KeyEvent.KEYCODE_VOLUME_UP -> return consume { adjustVolume(+5) }
            KeyEvent.KEYCODE_VOLUME_DOWN -> return consume { adjustVolume(-5) }
            KeyEvent.KEYCODE_VOLUME_MUTE -> return consume { toggleMute() }
            KeyEvent.KEYCODE_MENU -> {
                consumedDownKeys.add(code)
                if (event.repeatCount == 0) {
                    menuLongPressTriggered = false
                } else if (event.repeatCount >= 3 && !menuLongPressTriggered) {
                    menuLongPressTriggered = true
                    toggleMute()
                    refreshRemoteStateSnapshot()
                }
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (quickMenuOpen) {
                    return consume {
                        if (currentMenuPage != MenuPage.ROOT && !openedDirectlyToSubpage) {
                            renderMenuPage(MenuPage.ROOT)
                        } else {
                            closeQuickMenu()
                        }
                    }
                }
                if (interactiveHudOpen || seekBarVisible) {
                    return consume { hideAllHud() }
                }
                if (skipSegmentBanner.visibility == View.VISIBLE) {
                    return consume {
                        activeManualSkipSegment?.let { skippedSegmentIds.add(it.id) }
                        activeManualSkipSegment = null
                        skipSegmentBanner.visibility = View.GONE
                    }
                }
                return super.dispatchKeyEvent(event)
            }
        }

        if (quickMenuOpen) {
            return super.dispatchKeyEvent(event)
        }

        val exo = player ?: return super.dispatchKeyEvent(event)

        // When interactive HUD is open and Top Pill Bar has focus, let LEFT/RIGHT/OK navigate pills
        if (interactiveHudOpen && isTopBarFocused()) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_DOWN -> return consume { hideAllHud() }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> return consume {
                    exo.playWhenReady = !exo.playWhenReady
                    updateSeekBarUi()
                }
                else -> {
                    scheduleHudAutoHide()
                    return super.dispatchKeyEvent(event)
                }
            }
        }

        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (interactiveHudOpen) {
                    return consume {
                        focusFirstVisibleTopPill()
                        scheduleHudAutoHide()
                    }
                }
                // Instant Bluetooth volume control (works immediately & right after seeking!)
                return consume { adjustVolume(+5) }
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (interactiveHudOpen) {
                    return consume {
                        hideAllHud()
                        adjustVolume(-5)
                    }
                }
                return consume { adjustVolume(-5) }
            }

            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (isLiveTv && liveChannels.size > 1 && event.repeatCount == 0) {
                    return consume {
                        val nextIdx = (currentLiveChannelIdx + 1) % liveChannels.size
                        switchLiveChannel(nextIdx)
                    }
                }
                if (!isLiveTv && exo.isCurrentMediaItemSeekable) {
                    val stepMs = if (event.repeatCount >= 4) 30_000L else 15_000L
                    return consume {
                        val dur = exo.duration.coerceAtLeast(0L)
                        exo.seekTo((exo.currentPosition + stepMs).coerceAtMost(dur))
                        showSeekBarTransient()
                    }
                }
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (isLiveTv && liveChannels.size > 1 && event.repeatCount == 0) {
                    return consume {
                        val prevIdx = (currentLiveChannelIdx - 1 + liveChannels.size) % liveChannels.size
                        switchLiveChannel(prevIdx)
                    }
                }
                if (!isLiveTv && exo.isCurrentMediaItemSeekable) {
                    val stepMs = if (event.repeatCount >= 4) 30_000L else 15_000L
                    return consume {
                        exo.seekTo((exo.currentPosition - stepMs).coerceAtLeast(0L))
                        showSeekBarTransient()
                    }
                }
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> return consume {
                exo.playWhenReady = !exo.playWhenReady
                showInteractiveHud()
            }

            KeyEvent.KEYCODE_DPAD_CENTER -> {
                // 1-click Skip Intro / Next Episode when their non-focus-stealing banner is shown
                if (!interactiveHudOpen && skipSegmentBanner.visibility == View.VISIBLE) {
                    return consume { triggerActiveSkipSegment() }
                }
                if (!interactiveHudOpen && nextEpBanner.visibility == View.VISIBLE) {
                    return consume { playNextEpisode() }
                }
                return consume {
                    exo.playWhenReady = !exo.playWhenReady
                    showInteractiveHud()
                }
            }
        }

        return super.dispatchKeyEvent(event)
    }

    // =========================================================================
    // Background Tasks: External Subtitles, Progress Auto-Save, Next Ep, Stats
    // =========================================================================

    private fun fetchExternalSubtitlesAsync() {
        scope.launch {
            externalSubs = AddonEngine.fetchExternalSubtitles(this@PlayerActivity, contentType, videoId)
        }
    }

    private fun startProgressTicker() {
        progressTickJob?.cancel()
        progressTickJob = scope.launch {
            var tick = 0
            while (true) {
                delay(5_000)
                tick++
                if (!isLiveTv && contentType != "youtube") {
                    if (tick % 2 == 0) saveProgressNow(pushToCloud = false)
                    checkNextEpisodePrompt()
                }
                if (showStats) updateStatsOverlay()
            }
        }
    }

    private fun toggleStreamInfoOverlay() {
        infoBannerHideJob?.cancel()
        showStats = !showStats
        statsOverlay.visibility = if (showStats) View.VISIBLE else View.GONE
        if (showStats) updateStatsOverlay(force = true)
        hideAllHud()
    }

    private fun showTransientStreamInfoBanner() {
        updateStatsOverlay(force = true)
        statsOverlay.visibility = View.VISIBLE
        infoBannerHideJob?.cancel()
        infoBannerHideJob = scope.launch {
            delay(4500L)
            if (!showStats) statsOverlay.visibility = View.GONE
        }
    }

    private fun updateStatsOverlay(force: Boolean = false) {
        if (!showStats && !force) return
        val exo = player ?: return
        val vf = exo.videoFormat
        val af = exo.audioFormat

        val resTier = when {
            vf == null -> ""
            vf.height >= 2000 || vf.width >= 3500 -> "[4K UHD] "
            vf.height >= 1000 -> "[1080p] "
            vf.height >= 700 -> "[720p] "
            vf.height > 0 -> "[SD] "
            else -> ""
        }
        val fpsStr = if (vf != null && vf.frameRate > 0f) " @ ${String.format("%.1f", vf.frameRate)}fps" else ""
        val vCodec = vf?.sampleMimeType?.substringAfter("/")?.uppercase() ?: "N/A"
        val vDecShort = activeVideoDecoderName.substringAfterLast(".").take(22)
        val vDecTag = if (vDecShort.isNotBlank()) " • Dec: $vDecShort" else ""
        val vInfo = if (vf != null) {
            "$resTier${vf.width}x${vf.height}$fpsStr ($vCodec)$vDecTag"
        } else "Video: N/A"

        val aCodec = af?.sampleMimeType?.substringAfter("/")?.uppercase() ?: "N/A"
        val aDecShort = activeAudioDecoderName.substringAfterLast(".").take(18)
        val aDecTag = if (aDecShort.isNotBlank()) " ($aDecShort)" else ""
        val aInfo = if (af != null) {
            "${af.channelCount}ch ${af.sampleRate}Hz $aCodec$aDecTag [${UiHelpers.languageDisplayName(af.language)}]"
        } else "Audio: N/A"

        val bufSec = ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0)) / 1000
        val dropped = exo.videoDecoderCounters?.droppedBufferCount ?: 0
        val estBps = bandwidthMeter?.bitrateEstimate ?: 0L
        val bwMbps = if (estBps > 0L) String.format("%.1f Mbps", estBps / 1_000_000.0) else "N/A"
        val tempStr = readSocTempString()
        val s = TankStorage.getSettings(this)
        val nightTag = if (s.nightMode) "ON" else "OFF"
        val header = if (isLiveTv) {
            "LIVE CH ${currentLiveChannelIdx + 1}/${liveChannels.size} • Net: $bwMbps"
        } else {
            "Stream ${currentStreamIdx + 1}/${streams.size} • Net: $bwMbps"
        }
        statsOverlay.text = "$header\n$vInfo • Drops: $dropped\n$aInfo\nBuffer: ${bufSec}s • Vol: $appVolumePercent% • Night: $nightTag$tempStr"
    }

    private fun readSocTempString(): String {
        return runCatching {
            val f = File("/sys/class/thermal/thermal_zone0/temp")
            if (!f.canRead()) return@runCatching ""
            val raw = f.readText().trim().toDoubleOrNull() ?: return@runCatching ""
            val c = if (raw > 200.0) raw / 1000.0 else raw
            if (c in 10.0..115.0) String.format(" • SoC: %.0f°C", c) else ""
        }.getOrDefault("")
    }

    private fun findNextEpisode(): EpisodeItem? {
        if (isLiveTv || !MediaClassifier.isSeriesLike(contentType) || episodes.isEmpty()) return null
        val curIdx = episodes.indexOfFirst { it.id == videoId }
        if (curIdx < 0 || curIdx + 1 >= episodes.size) return null
        return episodes[curIdx + 1]
    }

    private fun checkNextEpisodePrompt() {
        val exo = player ?: return
        val next = findNextEpisode() ?: return
        val dur = exo.duration
        val pos = exo.currentPosition
        if (dur > 60_000 && dur - pos in 1..45_000 && !quickMenuOpen && skipSegmentBanner.visibility != View.VISIBLE) {
            nextEpBanner.text = "OK  •  Next: S${next.season}E${next.episode} • ${next.title}  ▶"
            if (nextEpBanner.visibility != View.VISIBLE) {
                nextEpBanner.visibility = View.VISIBLE
            }
        } else {
            nextEpBanner.visibility = View.GONE
        }
    }

    private fun playNextEpisode() {
        val next = findNextEpisode() ?: return
        saveProgressNow(pushToCloud = true)
        nextEpBanner.visibility = View.GONE
        UiHelpers.showQuickToast(this, "Loading S${next.season}E${next.episode}...")

        scope.launch {
            val nextStreams = AddonEngine.fetchStreams(
                context = this@PlayerActivity,
                type = contentType.ifBlank { "series" },
                videoId = next.id,
                isAnimeTitle = isAnimeTitle
            )
            if (nextStreams.isEmpty()) {
                UiHelpers.showQuickToast(this@PlayerActivity, "No streams found for next episode", long = true)
                return@launch
            }
            streams = nextStreams
            updateTopBarVisibility()
            videoId = next.id
            seasonNum = next.season
            episodeNum = next.episode
            episodeTitle = next.title
            displayTitle = "$contentName — S${next.season}E${next.episode}: ${next.title}"
            titleText.text = displayTitle
            externalSubs = emptyList()
            skipSegments = emptyList()
            skippedSegmentIds.clear()
            activeManualSkipSegment = null
            skipSegmentBanner.visibility = View.GONE
            fetchExternalSubtitlesAsync()
            fetchSkipSegmentsAsync()
            startStream(0, 0L)
        }
    }

    private fun saveProgressNow(pushToCloud: Boolean) {
        if (isLiveTv || contentType == "youtube") return
        val exo = player ?: return
        val dur = exo.duration
        val pos = exo.currentPosition
        if (dur > 30_000 && pos > 5_000) {
            val progress = WatchProgress(
                contentId = contentId,
                type = contentType,
                name = contentName,
                poster = contentPoster,
                videoId = videoId,
                season = seasonNum,
                episode = episodeNum,
                episodeTitle = episodeTitle,
                positionMs = pos,
                durationMs = dur
            )
            val appCtx = applicationContext
            scope.launch(Dispatchers.IO) {
                TankStorage.saveWatchProgress(appCtx, progress)
            }
            if (pushToCloud) {
                val movedEnough = videoId != lastCloudPushedVideoId ||
                    kotlin.math.abs(pos - lastCloudPushedPosMs) >= 10_000L ||
                    progress.isCompleted
                if (movedEnough) {
                    lastCloudPushedVideoId = videoId
                    lastCloudPushedPosMs = pos
                    NuvioCloudSync.pushWatchProgressAsync(this, progress)
                }
            }
        }
    }

    private fun releasePlayerOnly() {
        runCatching {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
        }
        loudnessEnhancer = null
        runCatching {
            equalizer?.enabled = false
            equalizer?.release()
        }
        equalizer = null
        activeAudioSessionId = C.AUDIO_SESSION_ID_UNSET
        playerView.player = null
        player?.release()
        player = null
    }

    override fun onStop() {
        super.onStop()
        TankStorage.updateSettings(this) { it.copy(appVolumePercent = appVolumePercent) }
        saveProgressNow(pushToCloud = true)
        player?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        PlayerRemoteBus.unregisterPlayer(this)
        TankStorage.updateSettings(this) { it.copy(appVolumePercent = appVolumePercent) }
        saveProgressNow(pushToCloud = true)
        progressTickJob?.cancel()
        skipCheckJob?.cancel()
        volumeHideJob?.cancel()
        hudHideJob?.cancel()
        infoBannerHideJob?.cancel()
        pendingYoutubeResolveJob?.cancel()
        seekRefreshJob?.cancel()
        subtitleShiftDebounceJob?.cancel()
        releasePlayerOnly()
        scope.cancel()
    }
}
