package com.nuvio.tank

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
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
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.pow

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private enum class MenuPage {
        ROOT, SUBTITLES, SUBTITLE_STYLE, AUDIO, VOLUME, ASPECT, SPEED, STREAMS, CHANNELS
    }

    private val scope = MainScope()
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private var mediaSourceFactory: DefaultMediaSourceFactory? = null

    // Lazy AudioFlinger DSP effects (only instantiated when actively needed)
    private var activeAudioSessionId = C.AUDIO_SESSION_ID_UNSET
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var equalizer: Equalizer? = null

    // Custom non-focus-stealing HUD & overlays
    private lateinit var topOverlayBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var topSubsBtn: Button
    private lateinit var topAudioBtn: Button
    private lateinit var topStreamsBtn: Button
    private lateinit var topChannelsBtn: Button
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
    private lateinit var nextEpBanner: Button
    private lateinit var quickMenuDrawer: FrameLayout
    private lateinit var quickMenuScroll: ScrollView
    private lateinit var quickMenuContent: LinearLayout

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
    private var youtubeVideoId: String? = null

    private var streams: List<StreamItem> = emptyList()
    private var currentStreamIdx = 0
    private var episodes: List<EpisodeItem> = emptyList()
    private var liveChannels: List<LiveChannel> = emptyList()
    private var currentLiveChannelIdx = 0
    private var externalSubs: List<ExternalSubtitle> = emptyList()
    private var activeExternalSub: ExternalSubtitle? = null

    // Playback, HUD, Menu & Key State
    private var appVolumePercent = 100 // 0..200 (0..100 perceptual curve, 105..200 LoudnessEnhancer)
    private var preMuteVolume = 100
    private var currentSpeed = 1.0f
    private var showStats = false
    private var interactiveHudOpen = false
    private var seekBarVisible = false
    private var quickMenuOpen = false
    private var currentMenuPage = MenuPage.ROOT

    private var failoverAttempts = 0
    private var forcedHlsRetry = false
    private var severeDropWindows = 0
    private var userManuallyPickedAudio = false
    private var lastAudioTrackSignature = ""
    private var autoSubApplied = false

    // Symmetric DOWN/UP key tracker to prevent leaked ACTION_UP events
    private val consumedDownKeys = HashSet<Int>()

    private var volumeHideJob: Job? = null
    private var hudHideJob: Job? = null
    private var progressTickJob: Job? = null
    private var seekRefreshJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        contentId = intent.getStringExtra("contentId") ?: ""
        contentType = intent.getStringExtra("type") ?: "movie"
        contentName = intent.getStringExtra("contentName") ?: ""
        contentPoster = intent.getStringExtra("contentPoster")
        videoId = intent.getStringExtra("videoId") ?: contentId
        displayTitle = intent.getStringExtra("displayTitle") ?: contentName
        seasonNum = intent.getIntExtra("season", 0)
        episodeNum = intent.getIntExtra("episode", 0)
        episodeTitle = intent.getStringExtra("episodeTitle") ?: ""
        resumePosMs = intent.getLongExtra("resumePosMs", 0L)
        isLiveTv = intent.getBooleanExtra("isLiveTv", false) || contentType == "live"
        currentStreamIdx = intent.getIntExtra("streamIndex", 0)

        val sessionId = intent.getLongExtra("sessionId", -1L)
        val payload = PlaybackSessionStore.get(sessionId)
        if (payload != null) {
            streams = payload.streams
            episodes = payload.episodes
            liveChannels = payload.liveChannels
            currentLiveChannelIdx = payload.liveChannelIndex
            externalSubs = payload.externalSubs
            youtubeVideoId = payload.youtubeVideoId
        } else {
            streams = AddonEngine.deserializeStreams(intent.getStringExtra("streamsJson"))
            episodes = AddonEngine.deserializeEpisodes(intent.getStringExtra("episodesJson"))
        }

        if (youtubeVideoId.isNullOrBlank()) {
            youtubeVideoId = streams.getOrNull(currentStreamIdx)?.ytId
        }

        appVolumePercent = TankStorage.getSettings(this).appVolumePercent.coerceIn(0, 200)
        if (appVolumePercent > 0) preMuteVolume = appVolumePercent

        if (streams.isEmpty()) {
            Toast.makeText(this, "No playable streams passed", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        buildLayout()
        if (!isLiveTv && contentType != "youtube" && externalSubs.isEmpty()) {
            fetchExternalSubtitlesAsync()
        }
        startStream(currentStreamIdx, if (isLiveTv) 0L else resumePosMs)
        startProgressTicker()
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

        // Disable Media3's built-in controller so UP/DOWN never gets hijacked by PlayerView
        playerView = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            useController = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        applySubtitleStyle()
        applyAspectMode()
        root.addView(playerView)

        // Top Interactive Pill Bar (shown when user presses OK; reachable via DPAD_UP while HUD is open)
        topOverlayBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#D90B0C12"))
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
        val hintText = TextView(this).apply {
            text = if (isLiveTv) {
                "▲ Focus Buttons / Volume  •  ☰ Menu  •  Back Hide"
            } else {
                "▲ Top Controls  •  ◀▶ Seek 15s  •  ☰ Menu  •  Back Hide"
            }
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
        topMenuBtn = makeTopPill("Menu ☰") { openQuickMenu(MenuPage.ROOT) }

        updateTopBarVisibility()

        topOverlayBar.addView(topSubsBtn)
        topOverlayBar.addView(topAudioBtn)
        topOverlayBar.addView(topStreamsBtn)
        topOverlayBar.addView(topChannelsBtn)
        topOverlayBar.addView(topMenuBtn)
        root.addView(topOverlayBar)

        // Bottom Lightweight Transport & Seek Bar (never steals DPAD focus)
        bottomSeekBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#D90B0C12"))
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
                Color.parseColor("#E611131C"),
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
            setBackgroundColor(Color.parseColor("#CC0B0C12"))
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

        // Next Episode Floating Banner
        nextEpBanner = Button(this).apply {
            text = "Next Episode  ▶"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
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
                bottomMargin = UiHelpers.dp(context, 82)
            }
            setOnClickListener { playNextEpisode() }
        }
        root.addView(nextEpBanner)

        // Right-Side Scroll-Preserving Direct-Picker Quick Menu Drawer
        quickMenuDrawer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F211131C"))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                UiHelpers.dp(context, 340),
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

    private fun updateTopBarVisibility() {
        topSubsBtn.visibility = if (isLiveTv) View.GONE else View.VISIBLE
        topStreamsBtn.visibility = if (streams.size > 1) View.VISIBLE else View.GONE
        topChannelsBtn.visibility = if (isLiveTv && liveChannels.size > 1) View.VISIBLE else View.GONE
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
            // Keep HUD visible if paused and user is actively navigating the Top Pill Bar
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
            focused === topMenuBtn
    }

    private fun focusFirstVisibleTopPill() {
        listOf(topSubsBtn, topAudioBtn, topStreamsBtn, topChannelsBtn, topMenuBtn)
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
        playStateLabel.text = "$stateWord  •  Vol $appVolumePercent%"

        if (isLiveTv) {
            timeLabel.text = "LIVE"
            seekTrack.visibility = View.GONE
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
    // Playback Lifecycle, FFmpeg Stereo Downmix, Smart Track Selection & Failover
    // =========================================================================

    private fun buildStereoDownmixMatrix(inputChannels: Int): ChannelMixingMatrix {
        // Explicit ITU/Dolby downmix weights scaled to avoid clipping over Bluetooth A2DP
        val coeffs = when (inputChannels) {
            1 -> floatArrayOf(1f)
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
        val outCh = if (inputChannels == 1) 1 else 2
        return ChannelMixingMatrix(inputChannels, outCh, coeffs)
    }

    private fun startStream(index: Int, seekMs: Long, forceHlsMime: Boolean = false) {
        val stream = streams.getOrNull(index) ?: return
        val url = stream.url ?: stream.externalUrl ?: return
        currentStreamIdx = index
        forcedHlsRetry = forceHlsMime
        severeDropWindows = 0
        userManuallyPickedAudio = false
        lastAudioTrackSignature = ""
        autoSubApplied = false
        activeExternalSub = null

        releasePlayerOnly()

        val okHttpFactory = OkHttpDataSource.Factory(NetworkClient.httpClient).apply {
            if (stream.headers.isNotEmpty()) setDefaultRequestProperties(stream.headers)
        }
        val dataSourceFactory = DefaultDataSource.Factory(this, okHttpFactory)

        // Rock-solid MPEG-TS extraction flags for IPTV live streams
        val extractorsFactory = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
            .setTsExtractorTimestampSearchBytes(188 * 1200)

        val msFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
        mediaSourceFactory = msFactory

        // Enable Jellyfin FFmpeg software audio decoder + stereo downmix for 5.1/7.1 over Bluetooth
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
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(downmix))
                    .build()
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        val settings = TankStorage.getSettings(this)

        val trackSelector = DefaultTrackSelector(this).apply {
            val builder = buildUponParameters()
                .setExceedAudioCapabilitiesIfNecessary(true)
                .setExceedRendererCapabilitiesIfNecessary(true)

            if (settings.preferredAudioLang != "auto") {
                builder.setPreferredAudioLanguages(*langAliases(settings.preferredAudioLang))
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

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
            .setTargetBufferBytes(16 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(msFactory)
            .setLoadControl(loadControl)
            .build()

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSessionIdChanged(
                eventTime: AnalyticsListener.EventTime,
                audioSessionId: Int
            ) {
                activeAudioSessionId = audioSessionId
                syncAudioEffects()
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                // Detect HEVC software slideshow on MT8127D and failover cleanly to H.264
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
                            Toast.makeText(
                                this@PlayerActivity,
                                "Heavy frame drops detected. Switching to ${nextS.resolution} ${nextS.codec}...",
                                Toast.LENGTH_LONG
                            ).show()
                            startStream(nextIdx, pos)
                        } else {
                            Toast.makeText(
                                this@PlayerActivity,
                                "Stream is dropping heavy frames. Press ☰ Menu to pick an H.264 stream.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                } else {
                    severeDropWindows = 0
                }
            }
        })

        exo.addListener(object : Player.Listener {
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

            override fun onPlayerError(error: PlaybackException) {
                // Live TV fallback: if an extensionless IPTV URL fails progressive parsing, retry as HLS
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
                        Toast.makeText(
                            this@PlayerActivity,
                            "Decode failed (${error.errorCodeName}). Switching to: ${nextS.resolution} ${nextS.codec}...",
                            Toast.LENGTH_LONG
                        ).show()
                        startStream(nextIdx, resumeAt)
                        return
                    }
                }
                Toast.makeText(
                    this@PlayerActivity,
                    "Playback error (${error.errorCodeName}). Choose another stream from the menu.",
                    Toast.LENGTH_LONG
                ).show()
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
                    applySoftwareVolume()
                    if (showStats) updateStatsOverlay()
                }
                if (seekBarVisible) updateSeekBarUi()
            }
        })

        player = exo
        playerView.player = exo
        if (!isLiveTv) exo.setPlaybackParameters(PlaybackParameters(currentSpeed))

        applyMediaSourceForStream(exo, stream, externalSub = null, forceHlsMime = forceHlsMime)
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
        forceHlsMime: Boolean = false
    ) {
        val videoUrl = stream.url ?: stream.externalUrl ?: return
        val videoItem = buildMediaItem(videoUrl, externalSub, forceHlsMime)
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
        forceHlsMime: Boolean = false
    ): MediaItem {
        val builder = MediaItem.Builder().setUri(streamUrl)
        if (forceHlsMime) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        if (externalSub != null) {
            val lower = externalSub.url.lowercase()
            val mime = when {
                lower.contains(".vtt") || lower.contains("fmt=vtt") -> MimeTypes.TEXT_VTT
                lower.contains(".ttml") || lower.contains("fmt=ttml") || lower.contains("fmt=srv") -> MimeTypes.APPLICATION_TTML
                lower.contains(".ass") || lower.contains(".ssa") -> MimeTypes.TEXT_SSA
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val subCfg = MediaItem.SubtitleConfiguration.Builder(Uri.parse(externalSub.url))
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

        var bestGroup: Tracks.Group? = null
        var bestIdx = -1
        var bestScore = Int.MIN_VALUE

        audioGroups.forEach { group ->
            for (i in 0 until group.length) {
                // Allow exceeds-capabilities so FFmpeg 5.1/7.1 tracks are never skipped over stereo Bluetooth
                if (!group.isTrackSupported(i, true)) continue
                val fmt = group.getTrackFormat(i)
                var score = 0

                val isAd = isAudioDescriptionOrCommentary(fmt)
                if (s.skipAudioDescription && isAd) {
                    score -= 500
                }

                if (s.preferredAudioLang != "auto") {
                    val rawLang = fmt.language.orEmpty().trim().lowercase()
                    val isUnd = rawLang.isBlank() || rawLang == "und" || rawLang == "zxx"
                    when {
                        matchesLanguage(fmt, s.preferredAudioLang) -> score += 200
                        isUnd && !hasExplicitForeignLabel(fmt.label, s.preferredAudioLang) -> score += 20
                        else -> score -= 120 // Prevents foreign FLAG_DEFAULT (e.g. Polish) from beating untagged English
                    }
                }

                if ((fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) score += 8
                if (fmt.channelCount >= 6 && !isAd) score += 12 // Prefer full theatrical 5.1/7.1 over 2.0 commentary/AD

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
            // Release LoudnessEnhancer when not boosting to keep AudioFlinger latency low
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
    // Clean Subtitles & Aspect Ratio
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

        playerView.subtitleView?.apply {
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setStyle(
                CaptionStyleCompat(
                    fg,
                    bg,
                    Color.TRANSPARENT,
                    edgeType,
                    Color.BLACK,
                    Typeface.SANS_SERIF
                )
            )
            setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, s.subtitleSizeSp)
            setBottomPaddingFraction(0.08f)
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
    // Scroll & Focus-Preserving Direct-Picker Quick Menu
    // =========================================================================

    private fun openQuickMenu(page: MenuPage = MenuPage.ROOT) {
        quickMenuOpen = true
        hideAllHud()
        quickMenuDrawer.visibility = View.VISIBLE
        renderMenuPage(page, preserveFocusKey = null)
    }

    private fun closeQuickMenu() {
        quickMenuOpen = false
        quickMenuDrawer.visibility = View.GONE
    }

    private fun renderMenuPage(page: MenuPage, preserveFocusKey: String? = null) {
        val isSamePageRefresh = (page == currentMenuPage && preserveFocusKey != null)
        val savedScrollY = if (isSamePageRefresh) quickMenuScroll.scrollY else 0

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
                    addBtn("root_subs", "Subtitles  (Embedded & Addons)  ▸") {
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
                if (isLiveTv && liveChannels.size > 1) {
                    addBtn("root_channels", "Switch Channel  (${currentLiveChannelIdx + 1}/${liveChannels.size})  ▸") {
                        renderMenuPage(MenuPage.CHANNELS)
                    }
                }
                if (streams.size > 1) {
                    addBtn("root_streams", "Switch Stream  (${currentStreamIdx + 1}/${streams.size})  ▸") {
                        renderMenuPage(MenuPage.STREAMS)
                    }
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
                val ytId = youtubeVideoId
                if (!ytId.isNullOrBlank() && SmartTubeHelper.findPreferredSmartTube(this) != null) {
                    addBtn("root_smarttube", "Open in SmartTube") {
                        SmartTubeHelper.openVideoInClient(this, ytId)
                        closeQuickMenu()
                    }
                }
                addBtn("root_ext", "Open in External Player") {
                    val url = streams.getOrNull(currentStreamIdx)?.url ?: return@addBtn
                    saveProgressNow()
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.parse(url), "video/*")
                        putExtra("title", displayTitle)
                    }
                    runCatching { startActivity(intent) }.onFailure {
                        Toast.makeText(this, "No external player installed", Toast.LENGTH_SHORT).show()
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

            MenuPage.AUDIO -> {
                addHeader("Audio Tracks")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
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
                                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                                    .build()
                                // Keep menu open at exact scroll/focus so user immediately hears the change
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

            MenuPage.SUBTITLES -> {
                addHeader("Subtitles")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                addBtn("sub_style_link", "Subtitle Size & Appearance  ▸") {
                    renderMenuPage(MenuPage.SUBTITLE_STYLE)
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
                                val selected = group.isTrackSelected(i) && !subsDisabled
                                val langName = UiHelpers.languageDisplayName(fmt.language)
                                val extra = fmt.label?.takeIf { it.isNotBlank() && !it.equals(langName, true) }
                                val label = if (extra != null) "$langName • $extra" else langName
                                val key = "sub_emb_${gIdx}_$i"
                                addBtn(key, if (selected) "✓ $label" else label, highlight = selected, preferFocus = selected) {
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
                                autoSubApplied = true
                                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .build()
                                applyMediaSourceForStream(exo, curStream, externalSub = sub)
                                exo.seekTo(curPos)
                                exo.prepare()
                                exo.playWhenReady = true
                                Toast.makeText(this, "Loaded ${sub.lang} subtitles", Toast.LENGTH_SHORT).show()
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
                addHeader("Live Channels (${liveChannels.size})")
                addBtn("back", "← Back") { renderMenuPage(MenuPage.ROOT) }
                liveChannels.take(80).forEachIndexed { idx, ch ->
                    val active = idx == currentLiveChannelIdx
                    val label = if (active) "✓ ${ch.name}" else ch.name
                    addBtn("ch_$idx", label, highlight = active, preferFocus = active) {
                        closeQuickMenu()
                        switchLiveChannel(idx)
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
        contentName = ch.name
        displayTitle = "LIVE  •  ${ch.name}"
        titleText.text = displayTitle

        if (ch.url.startsWith("http", ignoreCase = true)) {
            streams = listOf(StreamItem("Live TV", ch.name, ch.url, null, emptyMap(), resolution = "LIVE"))
            updateTopBarVisibility()
            startStream(0, 0L)
        } else if (!ch.addonChannelId.isNullOrBlank()) {
            Toast.makeText(this, "Switching to ${ch.name}...", Toast.LENGTH_SHORT).show()
            scope.launch {
                val resolved = AddonEngine.fetchStreams(
                    this@PlayerActivity,
                    ch.addonType ?: "tv",
                    ch.addonChannelId
                ).filter { !it.url.isNullOrBlank() }
                if (resolved.isEmpty()) {
                    Toast.makeText(this@PlayerActivity, "No stream for ${ch.name}", Toast.LENGTH_LONG).show()
                } else {
                    streams = resolved
                    updateTopBarVisibility()
                    startStream(0, 0L)
                }
            }
        }
    }

    // =========================================================================
    // Symmetric Remote Key Routing (Instant UP/DOWN Volume, Zero ACTION_UP Leaks)
    // =========================================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode

        // Symmetrically consume ACTION_UP for every key we handled on ACTION_DOWN
        if (event.action == KeyEvent.ACTION_UP) {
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

        // Physical Volume / Mute / Menu keys always work globally inside the player
        when (code) {
            KeyEvent.KEYCODE_VOLUME_UP -> return consume { adjustVolume(+5) }
            KeyEvent.KEYCODE_VOLUME_DOWN -> return consume { adjustVolume(-5) }
            KeyEvent.KEYCODE_VOLUME_MUTE -> return consume { toggleMute() }
            KeyEvent.KEYCODE_MENU -> return consume {
                if (quickMenuOpen) closeQuickMenu() else openQuickMenu(MenuPage.ROOT)
            }
            KeyEvent.KEYCODE_BACK -> {
                if (quickMenuOpen) {
                    return consume {
                        if (currentMenuPage != MenuPage.ROOT) renderMenuPage(MenuPage.ROOT)
                        else closeQuickMenu()
                    }
                }
                if (interactiveHudOpen || seekBarVisible) {
                    return consume { hideAllHud() }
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
                // Instant volume control (even right after seeking with LEFT/RIGHT!)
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
                if (nextEpBanner.visibility == View.VISIBLE && nextEpBanner.hasFocus()) {
                    return super.dispatchKeyEvent(event)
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
            while (true) {
                delay(5_000)
                if (!isLiveTv && contentType != "youtube") {
                    saveProgressNow()
                    checkNextEpisodePrompt()
                }
                if (showStats) updateStatsOverlay()
            }
        }
    }

    private fun updateStatsOverlay() {
        if (!showStats) return
        val exo = player ?: return
        val vf = exo.videoFormat
        val af = exo.audioFormat
        val vInfo = if (vf != null) {
            "${vf.width}x${vf.height} @ ${String.format("%.1f", vf.frameRate)}fps (${vf.sampleMimeType?.substringAfter("/")})"
        } else "Video: N/A"
        val aInfo = if (af != null) {
            "${af.channelCount}ch ${af.sampleRate}Hz (${af.sampleMimeType?.substringAfter("/")}) [${UiHelpers.languageDisplayName(af.language)}]"
        } else "Audio: N/A"
        val bufSec = ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0)) / 1000
        val nightTag = if (TankStorage.getSettings(this).nightMode) "ON" else "OFF"
        statsOverlay.text = "Stream ${currentStreamIdx + 1}/${streams.size}\n$vInfo\n$aInfo\nBuffer: ${bufSec}s • Vol: $appVolumePercent% • Night: $nightTag"
    }

    private fun findNextEpisode(): EpisodeItem? {
        if (isLiveTv || contentType != "series" || episodes.isEmpty()) return null
        val curIdx = episodes.indexOfFirst { it.id == videoId }
        if (curIdx < 0 || curIdx + 1 >= episodes.size) return null
        return episodes[curIdx + 1]
    }

    private fun checkNextEpisodePrompt() {
        val exo = player ?: return
        val next = findNextEpisode() ?: return
        val dur = exo.duration
        val pos = exo.currentPosition
        if (dur > 60_000 && dur - pos in 1..45_000) {
            nextEpBanner.text = "Next: S${next.season}E${next.episode} • ${next.title}  ▶"
            if (nextEpBanner.visibility != View.VISIBLE) {
                nextEpBanner.visibility = View.VISIBLE
            }
        } else {
            nextEpBanner.visibility = View.GONE
        }
    }

    private fun playNextEpisode() {
        val next = findNextEpisode() ?: return
        saveProgressNow()
        nextEpBanner.visibility = View.GONE
        Toast.makeText(this, "Loading S${next.season}E${next.episode}...", Toast.LENGTH_SHORT).show()

        scope.launch {
            val nextStreams = AddonEngine.fetchStreams(this@PlayerActivity, "series", next.id)
            if (nextStreams.isEmpty()) {
                Toast.makeText(this@PlayerActivity, "No streams found for next episode", Toast.LENGTH_LONG).show()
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
            fetchExternalSubtitlesAsync()
            startStream(0, 0L)
        }
    }

    private fun saveProgressNow() {
        if (isLiveTv || contentType == "youtube") return
        val exo = player ?: return
        val dur = exo.duration
        val pos = exo.currentPosition
        if (dur > 30_000 && pos > 5_000) {
            TankStorage.saveWatchProgress(
                this,
                WatchProgress(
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
            )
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
        saveProgressNow()
        player?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        TankStorage.updateSettings(this) { it.copy(appVolumePercent = appVolumePercent) }
        saveProgressNow()
        progressTickJob?.cancel()
        volumeHideJob?.cancel()
        hudHideJob?.cancel()
        seekRefreshJob?.cancel()
        releasePlayerOnly()
        scope.cancel()
    }
}
