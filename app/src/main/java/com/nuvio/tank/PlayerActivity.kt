package com.nuvio.tank

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Bundle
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
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private val scope = MainScope()
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var audioManager: AudioManager
    private var loudnessEnhancer: LoudnessEnhancer? = null

    // Overlays
    private lateinit var topTitleBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var volumeHud: LinearLayout
    private lateinit var volumeLabel: TextView
    private lateinit var volumeBarFill: View
    private lateinit var statsOverlay: TextView
    private lateinit var nextEpBanner: Button
    private lateinit var quickMenuDrawer: FrameLayout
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

    private var streams: List<StreamItem> = emptyList()
    private var currentStreamIdx = 0
    private var episodes: List<EpisodeItem> = emptyList()
    private var externalSubs: List<ExternalSubtitle> = emptyList()

    private var boostStep = 0 // 0..10 (each step = +120 mB = +1.2 dB; 10 = +12 dB)
    private var currentSpeed = 1.0f
    private var showStats = false
    private var controllerVisible = false
    private var quickMenuOpen = false
    private var failoverAttempts = 0

    private var volumeHideJob: Job? = null
    private var progressTickJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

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
        currentStreamIdx = intent.getIntExtra("streamIndex", 0)
        streams = AddonEngine.deserializeStreams(intent.getStringExtra("streamsJson"))
        episodes = AddonEngine.deserializeEpisodes(intent.getStringExtra("episodesJson"))

        if (streams.isEmpty()) {
            Toast.makeText(this, "No playable streams passed", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        buildLayout()
        fetchExternalSubtitlesAsync()
        startStream(currentStreamIdx, resumePosMs)
        startProgressTicker()
    }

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
            useController = true
            controllerShowTimeoutMs = 4000
            setControllerVisibilityListener(
                PlayerView.ControllerVisibilityListener { vis ->
                    controllerVisible = (vis == View.VISIBLE)
                    topTitleBar.visibility = vis
                }
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        applySubtitleStyle()
        applyAspectMode()
        root.addView(playerView)

        // Top Title + Controls Hint Bar (visible alongside PlayerView controller)
        topTitleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#AA0B0C12"))
            val p = UiHelpers.dp(context, 16)
            setPadding(p, UiHelpers.dp(context, 10), p, UiHelpers.dp(context, 10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        titleText = TextView(this).apply {
            text = displayTitle
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val hintText = TextView(this).apply {
            text = "▲▼ Volume  •  ◀▶ Seek  •  ☰ Menu"
            setTextColor(ThemeColors.ACCENT)
            textSize = 11.5f
        }
        topTitleBar.addView(titleText)
        topTitleBar.addView(hintText)
        root.addView(topTitleBar)

        // Volume & Boost HUD (top-center pill)
        volumeHud = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiHelpers.roundedBg(
                context,
                Color.parseColor("#DD11131C"),
                ThemeColors.ACCENT,
                strokeDp = 1,
                radiusDp = 10
            )
            val p = UiHelpers.dp(context, 14)
            setPadding(p, UiHelpers.dp(context, 10), p, UiHelpers.dp(context, 10))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                UiHelpers.dp(context, 240),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = UiHelpers.dp(context, 48) }
        }
        volumeLabel = TextView(this).apply {
            text = "Volume 50%"
            setTextColor(Color.WHITE)
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        val track = FrameLayout(this).apply {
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
        track.addView(volumeBarFill)
        volumeHud.addView(volumeLabel)
        volumeHud.addView(track)
        root.addView(volumeHud)

        // Lightweight Stream Stats Overlay (Nuvio ARC style)
        statsOverlay = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#BB0B0C12"))
            setTextColor(Color.parseColor("#A7F3D0"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            val p = UiHelpers.dp(context, 8)
            setPadding(p, p, p, p)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = UiHelpers.dp(context, 16)
                topMargin = UiHelpers.dp(context, 52)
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
                bottomMargin = UiHelpers.dp(context, 72)
            }
            setOnClickListener { playNextEpisode() }
        }
        root.addView(nextEpBanner)

        // Quick Menu Drawer (Right side overlay)
        quickMenuDrawer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#E811131C"))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                UiHelpers.dp(context, 310),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END
            )
        }
        val menuScroll = ScrollView(this).apply {
            val p = UiHelpers.dp(context, 16)
            setPadding(p, p, p, p)
        }
        quickMenuContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        menuScroll.addView(quickMenuContent)
        quickMenuDrawer.addView(menuScroll)
        root.addView(quickMenuDrawer)

        setContentView(root)
    }

    // =========================================================================
    // Playback Lifecycle + Hardware Decoder Fallback + Auto-Failover
    // =========================================================================

    private fun startStream(index: Int, seekMs: Long) {
        val stream = streams.getOrNull(index) ?: return
        val url = stream.url ?: stream.externalUrl ?: return
        currentStreamIdx = index

        releasePlayerOnly()

        val okHttpFactory = OkHttpDataSource.Factory(NetworkClient.httpClient).apply {
            if (stream.headers.isNotEmpty()) setDefaultRequestProperties(stream.headers)
        }
        val dataSourceFactory = DefaultDataSource.Factory(this, okHttpFactory)

        // Enable Media3 decoder fallback so unsupported hardware profiles can try software decoders
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
            .setTargetBufferBytes(16 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .build()

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSessionIdChanged(
                eventTime: AnalyticsListener.EventTime,
                audioSessionId: Int
            ) {
                attachLoudnessEnhancer(audioSessionId)
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val settings = TankStorage.getSettings(this@PlayerActivity)
                if (settings.autoFailover && failoverAttempts < 3) {
                    val nextIdx = findNextCandidateStream(currentStreamIdx)
                    if (nextIdx != null) {
                        failoverAttempts++
                        val nextS = streams[nextIdx]
                        Toast.makeText(
                            this@PlayerActivity,
                            "Decode failed (${error.errorCodeName}). Switching to: ${nextS.resolution} ${nextS.codec}...",
                            Toast.LENGTH_LONG
                        ).show()
                        startStream(nextIdx, exo.currentPosition.coerceAtLeast(seekMs))
                        return
                    }
                }
                Toast.makeText(
                    this@PlayerActivity,
                    "Playback error (${error.errorCodeName}). Press ☰ Menu to switch stream or open in External Player.",
                    Toast.LENGTH_LONG
                ).show()
                openQuickMenu()
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    failoverAttempts = 0
                    updateStatsOverlay()
                }
            }
        })

        player = exo
        playerView.player = exo
        exo.setPlaybackParameters(PlaybackParameters(currentSpeed))

        val mediaItem = buildMediaItem(url, null)
        exo.setMediaItem(mediaItem)
        if (seekMs > 5_000) exo.seekTo(seekMs)
        exo.prepare()
        exo.playWhenReady = true

        attachLoudnessEnhancer(exo.audioSessionId)
    }

    private fun buildMediaItem(streamUrl: String, externalSub: ExternalSubtitle?): MediaItem {
        val builder = MediaItem.Builder().setUri(streamUrl)
        if (externalSub != null) {
            val lower = externalSub.url.lowercase()
            val mime = when {
                lower.contains(".vtt") -> MimeTypes.TEXT_VTT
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

    private fun findNextCandidateStream(failedIdx: Int): Int? {
        for (i in (failedIdx + 1) until streams.size) {
            if (streams[i].url != null) return i
        }
        return null
    }

    // =========================================================================
    // Remote Volume Control (Bluetooth STREAM_MUSIC) + Software Boost
    // =========================================================================

    private fun attachLoudnessEnhancer(sessionId: Int) {
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
        runCatching {
            loudnessEnhancer?.release()
            loudnessEnhancer = LoudnessEnhancer(sessionId).apply {
                applyCurrentGain(this)
            }
        }
    }

    private fun applyCurrentGain(enhancer: LoudnessEnhancer?) {
        val settings = TankStorage.getSettings(this)
        val effectiveStep = if (settings.nightMode) boostStep.coerceAtMost(3) else boostStep
        runCatching {
            if (effectiveStep > 0) {
                enhancer?.setTargetGain(effectiveStep * 120) // up to +1200 mB (+12 dB)
                enhancer?.enabled = true
            } else {
                enhancer?.setTargetGain(0)
                enhancer?.enabled = false
            }
        }
        // Subtle volume attenuation in Night Mode when boost is 0
        player?.volume = if (settings.nightMode && effectiveStep == 0) 0.78f else 1.0f
    }

    private fun adjustVolume(delta: Int) {
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxBoost = TankStorage.getSettings(this).volumeBoostMaxStep

        if (delta > 0) {
            if (curVol < maxVol) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (curVol + 1).coerceAtMost(maxVol), 0)
            } else if (boostStep < maxBoost) {
                boostStep++
                applyCurrentGain(loudnessEnhancer)
            }
        } else {
            if (boostStep > 0) {
                boostStep--
                applyCurrentGain(loudnessEnhancer)
            } else if (curVol > 0) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (curVol - 1).coerceAtLeast(0), 0)
            }
        }
        showVolumeHud()
    }

    private fun showVolumeHud() {
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val pct = (curVol * 100) / maxVol
        val totalPct = pct + (boostStep * 10)

        volumeLabel.text = if (boostStep > 0) {
            "Volume $pct%  +  Boost ${boostStep * 10}%"
        } else {
            "Bluetooth / Media Volume: $pct%"
        }
        volumeBarFill.setBackgroundColor(
            if (boostStep > 0) ThemeColors.BADGE_WARN_TEXT else ThemeColors.ACCENT
        )

        val barMaxPx = UiHelpers.dp(this, 212)
        val fillRatio = (totalPct / 200f).coerceIn(0f, 1f)
        volumeBarFill.layoutParams = FrameLayout.LayoutParams(
            (barMaxPx * fillRatio).toInt().coerceAtLeast(UiHelpers.dp(this, 4)),
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        volumeHud.visibility = View.VISIBLE
        volumeHideJob?.cancel()
        volumeHideJob = scope.launch {
            delay(1800)
            volumeHud.visibility = View.GONE
        }
    }

    // =========================================================================
    // Clean Subtitle Styling & Aspect Mode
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
        val mode = when (TankStorage.getSettings(this).aspectMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        playerView.resizeMode = mode
    }

    // =========================================================================
    // In-Player Quick Menu (Press ☰ Menu Button on Fire TV Remote)
    // =========================================================================

    private fun openQuickMenu() {
        quickMenuOpen = true
        playerView.hideController()
        quickMenuDrawer.visibility = View.VISIBLE
        renderQuickMenuRoot()
    }

    private fun closeQuickMenu() {
        quickMenuOpen = false
        quickMenuDrawer.visibility = View.GONE
    }

    private fun makeMenuButton(label: String, highlight: Boolean = false, onClick: () -> Unit): Button {
        return Button(this).apply {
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
    }

    private fun renderQuickMenuRoot() {
        quickMenuContent.removeAllViews()
        val s = TankStorage.getSettings(this)

        quickMenuContent.addView(TextView(this).apply {
            text = "Player Menu"
            setTextColor(ThemeColors.ACCENT)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })

        val firstBtn = makeMenuButton("Subtitles (Embedded & Addons)") { renderSubtitleMenu() }
        quickMenuContent.addView(firstBtn)
        quickMenuContent.addView(makeMenuButton("Audio Tracks") { renderAudioMenu() })

        val subSizeLabel = "${s.subtitleSizeSp.toInt()}sp • ${if (s.subtitleYellow) "Yellow" else "White"}"
        quickMenuContent.addView(makeMenuButton("Subtitle Appearance ($subSizeLabel)") {
            val nextSize = when (s.subtitleSizeSp.toInt()) {
                18 -> 21f
                21 -> 25f
                25 -> 29f
                else -> 18f
            }
            TankStorage.updateSettings(this) { it.copy(subtitleSizeSp = nextSize) }
            applySubtitleStyle()
            renderQuickMenuRoot()
        })

        val aspectLabel = when (s.aspectMode) {
            1 -> "Zoom"
            2 -> "Fill"
            else -> "Fit"
        }
        quickMenuContent.addView(makeMenuButton("Aspect Ratio: $aspectLabel") {
            TankStorage.updateSettings(this) { it.copy(aspectMode = (it.aspectMode + 1) % 3) }
            applyAspectMode()
            renderQuickMenuRoot()
        })

        quickMenuContent.addView(makeMenuButton("Playback Speed: ${currentSpeed}x") {
            currentSpeed = when (currentSpeed) {
                1.0f -> 1.25f
                1.25f -> 1.5f
                1.5f -> 0.75f
                else -> 1.0f
            }
            player?.setPlaybackParameters(PlaybackParameters(currentSpeed))
            renderQuickMenuRoot()
        })

        quickMenuContent.addView(makeMenuButton("Volume Boost: +${boostStep * 10}%") {
            boostStep = (boostStep + 2) % 12
            applyCurrentGain(loudnessEnhancer)
            showVolumeHud()
            renderQuickMenuRoot()
        })

        quickMenuContent.addView(makeMenuButton("Night Mode: ${if (s.nightMode) "ON" else "OFF"}") {
            TankStorage.updateSettings(this) { it.copy(nightMode = !it.nightMode) }
            applyCurrentGain(loudnessEnhancer)
            renderQuickMenuRoot()
        })

        quickMenuContent.addView(makeMenuButton("Switch Stream (${currentStreamIdx + 1}/${streams.size})") {
            renderStreamSwitchMenu()
        })

        quickMenuContent.addView(makeMenuButton("Stream Stats Overlay: ${if (showStats) "ON" else "OFF"}") {
            showStats = !showStats
            statsOverlay.visibility = if (showStats) View.VISIBLE else View.GONE
            updateStatsOverlay()
            renderQuickMenuRoot()
        })

        quickMenuContent.addView(makeMenuButton("Open in External Player (VLC/MX)") {
            val url = streams.getOrNull(currentStreamIdx)?.url ?: return@makeMenuButton
            saveProgressNow()
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(url), "video/*")
                putExtra("title", displayTitle)
            }
            runCatching { startActivity(intent) }.onFailure {
                Toast.makeText(this, "No external player installed", Toast.LENGTH_SHORT).show()
            }
            closeQuickMenu()
        })

        quickMenuContent.addView(makeMenuButton("Close Menu") { closeQuickMenu() })
        firstBtn.requestFocus()
    }

    private fun renderAudioMenu() {
        quickMenuContent.removeAllViews()
        quickMenuContent.addView(TextView(this).apply {
            text = "Audio Tracks"
            setTextColor(ThemeColors.ACCENT)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })

        val backBtn = makeMenuButton("← Back") { renderQuickMenuRoot() }
        quickMenuContent.addView(backBtn)

        val exo = player ?: return
        val groups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (groups.isEmpty()) {
            quickMenuContent.addView(TextView(this).apply {
                text = "No selectable audio tracks."
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 12f
            })
        } else {
            groups.forEach { group ->
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    val selected = group.isTrackSelected(i)
                    val label = buildList {
                        add(fmt.label ?: fmt.language?.uppercase() ?: "Track ${i + 1}")
                        if (fmt.channelCount > 0) add("${fmt.channelCount}ch")
                        fmt.sampleMimeType?.substringAfter("/")?.uppercase()?.let { add(it) }
                    }.joinToString(" • ")

                    quickMenuContent.addView(
                        makeMenuButton(if (selected) "✓ $label" else label, highlight = selected) {
                            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                                .build()
                            closeQuickMenu()
                        }
                    )
                }
            }
        }
        backBtn.requestFocus()
    }

    private fun renderSubtitleMenu() {
        quickMenuContent.removeAllViews()
        quickMenuContent.addView(TextView(this).apply {
            text = "Subtitles"
            setTextColor(ThemeColors.ACCENT)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })

        val backBtn = makeMenuButton("← Back") { renderQuickMenuRoot() }
        quickMenuContent.addView(backBtn)

        val exo = player ?: return
        quickMenuContent.addView(makeMenuButton("Off (Disable Subtitles)") {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            closeQuickMenu()
        })

        // Embedded subtitle tracks
        val groups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        groups.forEach { group ->
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val selected = group.isTrackSelected(i) && !exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
                val label = fmt.label ?: fmt.language?.uppercase() ?: "Embedded Track ${i + 1}"
                quickMenuContent.addView(
                    makeMenuButton(if (selected) "✓ $label" else label, highlight = selected) {
                        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            .build()
                        closeQuickMenu()
                    }
                )
            }
        }

        // External Stremio/Nuvio addon subtitles
        if (externalSubs.isNotEmpty()) {
            quickMenuContent.addView(TextView(this).apply {
                text = "Addon Subtitles (${externalSubs.size})"
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 12f
                setPadding(0, UiHelpers.dp(context, 10), 0, UiHelpers.dp(context, 6))
            })
            externalSubs.take(12).forEach { sub ->
                quickMenuContent.addView(makeMenuButton("🌐 ${sub.lang} • ${sub.addonName}") {
                    val curPos = exo.currentPosition
                    val curUrl = streams.getOrNull(currentStreamIdx)?.url ?: return@makeMenuButton
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .build()
                    exo.setMediaItem(buildMediaItem(curUrl, sub))
                    exo.seekTo(curPos)
                    exo.prepare()
                    exo.playWhenReady = true
                    Toast.makeText(this, "Loaded ${sub.lang} subtitles", Toast.LENGTH_SHORT).show()
                    closeQuickMenu()
                })
            }
        }

        backBtn.requestFocus()
    }

    private fun renderStreamSwitchMenu() {
        quickMenuContent.removeAllViews()
        quickMenuContent.addView(TextView(this).apply {
            text = "Switch Stream"
            setTextColor(ThemeColors.ACCENT)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })
        val backBtn = makeMenuButton("← Back") { renderQuickMenuRoot() }
        quickMenuContent.addView(backBtn)

        val curPos = player?.currentPosition ?: 0L
        streams.forEachIndexed { idx, s ->
            val active = idx == currentStreamIdx
            val tag = if (s.tankFriendly) "✓" else "⚠"
            val label = "$tag ${s.resolution} ${s.codec} — ${s.title}".trim()
            quickMenuContent.addView(
                makeMenuButton(label.take(64), highlight = active) {
                    closeQuickMenu()
                    startStream(idx, curPos)
                }
            )
        }
        backBtn.requestFocus()
    }

    // =========================================================================
    // Remote Key Routing (Volume, Seek, Play/Pause, Menu)
    // =========================================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    if (quickMenuOpen) closeQuickMenu() else openQuickMenu()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (quickMenuOpen) {
                        closeQuickMenu()
                        return true
                    }
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    adjustVolume(+1)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    adjustVolume(-1)
                    return true
                }
            }

            if (quickMenuOpen) {
                return super.dispatchKeyEvent(event)
            }

            val exo = player
            if (exo != null) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (!controllerVisible) {
                            adjustVolume(+1)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (!controllerVisible) {
                            adjustVolume(-1)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        if (!controllerVisible) {
                            exo.seekTo((exo.currentPosition + 15_000).coerceAtMost(exo.duration.coerceAtLeast(0)))
                            playerView.showController()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        if (!controllerVisible) {
                            exo.seekTo((exo.currentPosition - 15_000).coerceAtLeast(0))
                            playerView.showController()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        exo.playWhenReady = !exo.playWhenReady
                        playerView.showController()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER -> {
                        if (nextEpBanner.visibility == View.VISIBLE && nextEpBanner.hasFocus()) {
                            return super.dispatchKeyEvent(event)
                        }
                        if (!controllerVisible) {
                            exo.playWhenReady = !exo.playWhenReady
                            playerView.showController()
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // =========================================================================
    // Background Tasks: External Subtitles, Progress Auto-Save, Next Episode, Stats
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
                saveProgressNow()
                checkNextEpisodePrompt()
                if (showStats) updateStatsOverlay()
            }
        }
    }

    private fun updateStatsOverlay() {
        if (!showStats) return
        val exo = player ?: return
        val vf = exo.videoFormat
        val af = exo.audioFormat
        val vInfo = if (vf != null) "${vf.width}x${vf.height} @ ${String.format("%.1f", vf.frameRate)}fps (${vf.sampleMimeType?.substringAfter("/")})" else "Video: N/A"
        val aInfo = if (af != null) "${af.channelCount}ch ${af.sampleRate}Hz (${af.sampleMimeType?.substringAfter("/")})" else "Audio: N/A"
        val bufSec = ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0)) / 1000
        statsOverlay.text = "Stream ${currentStreamIdx + 1}/${streams.size}\n$vInfo\n$aInfo\nBuffer: ${bufSec}s • Boost: +${boostStep * 10}%"
    }

    private fun findNextEpisode(): EpisodeItem? {
        if (contentType != "series" || episodes.isEmpty()) return null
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
            videoId = next.id
            seasonNum = next.season
            episodeNum = next.episode
            episodeTitle = next.title
            displayTitle = "$contentName — S${next.season}E${next.episode}: ${next.title}"
            titleText.text = displayTitle
            fetchExternalSubtitlesAsync()
            startStream(0, 0L)
        }
    }

    private fun saveProgressNow() {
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
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
        playerView.player = null
        player?.release()
        player = null
    }

    override fun onStop() {
        super.onStop()
        saveProgressNow()
        player?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        saveProgressNow()
        progressTickJob?.cancel()
        volumeHideJob?.cancel()
        releasePlayerOnly()
        scope.cancel()
    }
}
