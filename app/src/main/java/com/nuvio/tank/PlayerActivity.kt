package com.nuvio.tank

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
import kotlin.math.pow

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private enum class MenuPage {
        ROOT, SUBTITLES, SUBTITLE_STYLE, AUDIO, VOLUME, ASPECT, SPEED, STREAMS
    }

    private val scope = MainScope()
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var equalizer: Equalizer? = null

    // Overlays
    private lateinit var topOverlayBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var topStreamsBtn: Button
    private lateinit var topSubsBtn: Button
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

    private var streams: List<StreamItem> = emptyList()
    private var currentStreamIdx = 0
    private var episodes: List<EpisodeItem> = emptyList()
    private var externalSubs: List<ExternalSubtitle> = emptyList()
    private var activeExternalSub: ExternalSubtitle? = null

    // Playback & Audio state
    private var appVolumePercent = 100 // 0..200 (0..100 ExoPlayer curve, 105..200 LoudnessEnhancer)
    private var preMuteVolume = 100
    private var currentSpeed = 1.0f
    private var showStats = false
    private var controllerVisible = false
    private var quickMenuOpen = false
    private var currentMenuPage = MenuPage.ROOT
    private var failoverAttempts = 0
    private var autoTracksApplied = false

    private var volumeHideJob: Job? = null
    private var progressTickJob: Job? = null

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
        streams = AddonEngine.deserializeStreams(intent.getStringExtra("streamsJson"))
        episodes = AddonEngine.deserializeEpisodes(intent.getStringExtra("episodesJson"))

        appVolumePercent = TankStorage.getSettings(this).appVolumePercent.coerceIn(0, 200)
        if (appVolumePercent > 0) preMuteVolume = appVolumePercent

        if (streams.isEmpty()) {
            Toast.makeText(this, "No playable streams passed", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        buildLayout()
        if (!isLiveTv) fetchExternalSubtitlesAsync()
        startStream(currentStreamIdx, if (isLiveTv) 0L else resumePosMs)
        startProgressTicker()
    }

    // =========================================================================
    // Layout & On-Screen Overlays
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
            useController = true
            controllerAutoShow = false // Keeps UP/DOWN free for instant volume control on start
            controllerShowTimeoutMs = 4500
            setControllerVisibilityListener(
                PlayerView.ControllerVisibilityListener { vis ->
                    controllerVisible = (vis == View.VISIBLE)
                    topOverlayBar.visibility = if (controllerVisible && !quickMenuOpen) View.VISIBLE else View.GONE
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

        // Top Bar: Title + 1-Click Player Controls (visible whenever ExoPlayer HUD is shown)
        topOverlayBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#CC0B0C12"))
            val hPad = UiHelpers.dp(context, 16)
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
            text = if (isLiveTv) "▲▼ Volume  •  ☰ Menu" else "▲▼ Volume  •  ◀▶ Seek 15s  •  ☰ Menu"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
        }
        titleCol.addView(titleText)
        titleCol.addView(hintText)
        topOverlayBar.addView(titleCol)

        fun makeTopPill(label: String, onClick: () -> Unit): Button {
            return Button(this).apply {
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
                    if (hasFocus && controllerVisible) playerView.showController()
                }
                setOnClickListener { onClick() }
            }
        }

        topSubsBtn = makeTopPill("Subtitles") { openQuickMenu(MenuPage.SUBTITLES) }
        val topAudioBtn = makeTopPill("Audio") { openQuickMenu(MenuPage.AUDIO) }
        topStreamsBtn = makeTopPill("Streams") { openQuickMenu(MenuPage.STREAMS) }
        val topMenuBtn = makeTopPill("Menu ☰") { openQuickMenu(MenuPage.ROOT) }

        if (isLiveTv) topSubsBtn.visibility = View.GONE
        if (streams.size <= 1) topStreamsBtn.visibility = View.GONE

        topOverlayBar.addView(topSubsBtn)
        topOverlayBar.addView(topAudioBtn)
        topOverlayBar.addView(topStreamsBtn)
        topOverlayBar.addView(topMenuBtn)
        root.addView(topOverlayBar)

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
            ).apply { topMargin = UiHelpers.dp(context, 56) }
        }
        volumeLabel = TextView(this).apply {
            text = "Volume: 100%"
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

        // Lightweight Stream Stats Overlay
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
                bottomMargin = UiHelpers.dp(context, 78)
            }
            setOnClickListener { playNextEpisode() }
        }
        root.addView(nextEpBanner)

        // Right-Side Direct-Picker Quick Menu Drawer
        quickMenuDrawer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F011131C"))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                UiHelpers.dp(context, 330),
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

    // =========================================================================
    // Playback Lifecycle, Auto-Language/AD Filtering & Auto-Failover
    // =========================================================================

    private fun startStream(index: Int, seekMs: Long) {
        val stream = streams.getOrNull(index) ?: return
        val url = stream.url ?: stream.externalUrl ?: return
        currentStreamIdx = index
        autoTracksApplied = false
        activeExternalSub = null

        releasePlayerOnly()

        val okHttpFactory = OkHttpDataSource.Factory(NetworkClient.httpClient).apply {
            if (stream.headers.isNotEmpty()) setDefaultRequestProperties(stream.headers)
        }
        val dataSourceFactory = DefaultDataSource.Factory(this, okHttpFactory)

        // Allow software decoder fallback if MT8127D hardware decoder rejects a profile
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

        // Apply preferred language baseline before tracks arrive
        val settings = TankStorage.getSettings(this)
        val trackParams = exo.trackSelectionParameters.buildUpon().apply {
            if (settings.preferredAudioLang != "auto") {
                setPreferredAudioLanguage(settings.preferredAudioLang)
            }
            if (settings.skipAudioDescription) {
                setPreferredAudioRoleFlags(0)
            }
            when (settings.preferredSubLang) {
                "off" -> setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                "auto" -> setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                else -> {
                    setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    setPreferredTextLanguage(settings.preferredSubLang)
                }
            }
        }.build()
        exo.trackSelectionParameters = trackParams

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSessionIdChanged(
                eventTime: AnalyticsListener.EventTime,
                audioSessionId: Int
            ) {
                attachAudioEffects(audioSessionId)
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (!autoTracksApplied && tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO }) {
                    autoTracksApplied = true
                    applySmartTrackSelection(exo, tracks)
                }
                if (showStats) updateStatsOverlay()
            }

            override fun onPlayerError(error: PlaybackException) {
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
                openQuickMenu(if (streams.size > 1) MenuPage.STREAMS else MenuPage.ROOT)
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    failoverAttempts = 0
                    applySoftwareVolume()
                    if (showStats) updateStatsOverlay()
                }
            }
        })

        player = exo
        playerView.player = exo
        playerView.hideController()
        if (!isLiveTv) exo.setPlaybackParameters(PlaybackParameters(currentSpeed))

        exo.setMediaItem(buildMediaItem(url, null))
        if (!isLiveTv && seekMs > 5_000) exo.seekTo(seekMs)
        exo.prepare()
        exo.playWhenReady = true

        attachAudioEffects(exo.audioSessionId)
        applySoftwareVolume()
    }

    private fun applySmartTrackSelection(exo: ExoPlayer, tracks: Tracks) {
        val s = TankStorage.getSettings(this)
        val builder = exo.trackSelectionParameters.buildUpon()
        var modified = false

        // 1. Audio track selection (Preferred language + Skip Audio Description / Commentary)
        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audioGroups.isNotEmpty()) {
            var bestGroup: Tracks.Group? = null
            var bestIdx = -1
            var bestScore = Int.MIN_VALUE

            audioGroups.forEach { group ->
                for (i in 0 until group.length) {
                    if (!group.isTrackSupported(i)) continue
                    val fmt = group.getTrackFormat(i)
                    var score = 0

                    if (s.preferredAudioLang != "auto" && matchesLanguage(fmt, s.preferredAudioLang)) {
                        score += 120
                    }
                    if (s.skipAudioDescription && isAudioDescriptionOrCommentary(fmt)) {
                        score -= 250
                    }
                    if ((fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) {
                        score += 10
                    }
                    val mime = fmt.sampleMimeType.orEmpty().lowercase()
                    if (mime.contains("aac") || mime.contains("ac3") || mime.contains("eac3")) {
                        score += 6
                    }

                    if (score > bestScore) {
                        bestScore = score
                        bestGroup = group
                        bestIdx = i
                    }
                }
            }

            if (bestGroup != null && bestIdx >= 0) {
                builder.setOverrideForType(TrackSelectionOverride(bestGroup!!.mediaTrackGroup, bestIdx))
                modified = true
            }
        }

        // 2. Embedded subtitle selection (skipped if user loaded an external addon subtitle)
        if (!isLiveTv && activeExternalSub == null) {
            when (s.preferredSubLang) {
                "off" -> {
                    builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    modified = true
                }
                "auto" -> Unit
                else -> {
                    val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                    var bestSubGroup: Tracks.Group? = null
                    var bestSubIdx = -1
                    var bestSubScore = Int.MIN_VALUE

                    textGroups.forEach { group ->
                        for (i in 0 until group.length) {
                            if (!group.isTrackSupported(i)) continue
                            val fmt = group.getTrackFormat(i)
                            if (!matchesLanguage(fmt, s.preferredSubLang)) continue
                            var score = 50
                            val lbl = fmt.label.orEmpty().lowercase()
                            if (!lbl.contains("forced") && !lbl.contains("signs")) score += 20
                            if (!lbl.contains("sdh") && !lbl.contains("cc")) score += 5
                            if ((fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) score += 8
                            if (score > bestSubScore) {
                                bestSubScore = score
                                bestSubGroup = group
                                bestSubIdx = i
                            }
                        }
                    }

                    if (bestSubGroup != null && bestSubIdx >= 0) {
                        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        builder.setOverrideForType(TrackSelectionOverride(bestSubGroup!!.mediaTrackGroup, bestSubIdx))
                        modified = true
                    }
                }
            }
        }

        if (modified) {
            exo.trackSelectionParameters = builder.build()
        }
    }

    private fun matchesLanguage(fmt: Format, prefCode: String): Boolean {
        val lang = fmt.language.orEmpty().lowercase()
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
            lang == tok || lang.startsWith("$tok-") || Regex("\\b${Regex.escape(tok)}\\b").containsMatchIn(label)
        }
    }

    private fun isAudioDescriptionOrCommentary(fmt: Format): Boolean {
        if ((fmt.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) != 0) return true
        if ((fmt.roleFlags and C.ROLE_FLAG_COMMENTARY) != 0) return true
        val lbl = fmt.label.orEmpty().lowercase()
        return Regex("\\b(ad|audio\\s*desc\\w*|descriptive|visually\\s*impaired|commentary|blind)\\b")
            .containsMatchIn(lbl)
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
    // 0%–200% Software Volume (Bluetooth-Safe) + Real EQ Night/Dialogue Mode
    // =========================================================================

    private fun attachAudioEffects(sessionId: Int) {
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
        runCatching {
            loudnessEnhancer?.release()
            loudnessEnhancer = LoudnessEnhancer(sessionId)
        }
        runCatching {
            equalizer?.release()
            equalizer = Equalizer(0, sessionId)
        }
        applySoftwareVolume()
        applyNightModeEq()
    }

    private fun applySoftwareVolume() {
        val vol = appVolumePercent.coerceIn(0, 200)
        val exo = player

        if (vol <= 100) {
            // Perceptual attenuation curve so 50% sounds genuinely half as loud over Bluetooth
            val norm = vol / 100.0
            val gain = if (vol == 0) 0f else norm.pow(1.8).toFloat()
            exo?.volume = gain
            runCatching {
                loudnessEnhancer?.setTargetGain(0)
                loudnessEnhancer?.enabled = false
            }
        } else {
            exo?.volume = 1.0f
            val boostMb = (vol - 100) * 12 // 105% = +60 mB ... 200% = +1200 mB (+12 dB)
            runCatching {
                loudnessEnhancer?.setTargetGain(boostMb)
                loudnessEnhancer?.enabled = true
            }
        }
    }

    private fun applyNightModeEq() {
        val nightOn = TankStorage.getSettings(this).nightMode
        val eq = equalizer ?: return
        runCatching {
            val bands = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            val minLvl = range[0].toInt()
            val maxLvl = range[1].toInt()

            for (i in 0 until bands) {
                val band = i.toShort()
                val freqMhz = eq.getCenterFreq(band)
                val targetMb = when {
                    !nightOn -> 0
                    freqMhz < 250_000 -> -700                   // Cut bass rumble & explosions (-7 dB)
                    freqMhz in 800_000..4_000_000 -> 450        // Boost speech / vocal clarity (+4.5 dB)
                    freqMhz > 8_000_000 -> -200                 // Tame harsh highs (-2 dB)
                    else -> 0
                }
                eq.setBandLevel(band, targetMb.coerceIn(minLvl, maxLvl).toShort())
            }
            eq.enabled = nightOn
        }
    }

    private fun adjustVolume(deltaPercent: Int) {
        appVolumePercent = (appVolumePercent + deltaPercent).coerceIn(0, 200)
        if (appVolumePercent > 0) preMuteVolume = appVolumePercent
        applySoftwareVolume()
        showVolumeHud()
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
        val mode = when (TankStorage.getSettings(this).aspectMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        playerView.resizeMode = mode
    }

    // =========================================================================
    // Direct-Picker Quick Menu (No Click-to-Cycle)
    // =========================================================================

    private fun openQuickMenu(page: MenuPage = MenuPage.ROOT) {
        quickMenuOpen = true
        playerView.hideController()
        topOverlayBar.visibility = View.GONE
        quickMenuDrawer.visibility = View.VISIBLE
        renderMenuPage(page)
    }

    private fun closeQuickMenu() {
        quickMenuOpen = false
        quickMenuDrawer.visibility = View.GONE
    }

    private fun renderMenuPage(page: MenuPage) {
        currentMenuPage = page
        quickMenuContent.removeAllViews()
        quickMenuScroll.scrollTo(0, 0)
        when (page) {
            MenuPage.ROOT -> renderQuickMenuRoot()
            MenuPage.SUBTITLES -> renderSubtitleMenu()
            MenuPage.SUBTITLE_STYLE -> renderSubtitleStyleMenu()
            MenuPage.AUDIO -> renderAudioMenu()
            MenuPage.VOLUME -> renderVolumeMenu()
            MenuPage.ASPECT -> renderAspectMenu()
            MenuPage.SPEED -> renderSpeedMenu()
            MenuPage.STREAMS -> renderStreamSwitchMenu()
        }
    }

    private fun addMenuHeader(title: String) {
        quickMenuContent.addView(TextView(this).apply {
            text = title
            setTextColor(ThemeColors.ACCENT)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })
    }

    private fun addMenuSectionLabel(label: String) {
        quickMenuContent.addView(TextView(this).apply {
            text = label
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(UiHelpers.dp(context, 2), UiHelpers.dp(context, 10), 0, UiHelpers.dp(context, 5))
        })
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
        val s = TankStorage.getSettings(this)
        addMenuHeader("Player Menu")

        val firstBtn = makeMenuButton(
            "Volume & Night Mode  ($appVolumePercent%${if (s.nightMode) " • Night ON" else ""})"
        ) { renderMenuPage(MenuPage.VOLUME) }
        quickMenuContent.addView(firstBtn)

        if (!isLiveTv) {
            quickMenuContent.addView(makeMenuButton("Subtitles  (Embedded & Addons)") {
                renderMenuPage(MenuPage.SUBTITLES)
            })
            val edgeShort = when (s.subtitleEdgeStyle) {
                0 -> "Outline"
                1 -> "Shadow"
                else -> "Box"
            }
            quickMenuContent.addView(
                makeMenuButton("Subtitle Style  (${s.subtitleSizeSp.toInt()}sp • $edgeShort)") {
                    renderMenuPage(MenuPage.SUBTITLE_STYLE)
                }
            )
        }

        quickMenuContent.addView(makeMenuButton("Audio Tracks") { renderMenuPage(MenuPage.AUDIO) })

        val aspectLabel = when (s.aspectMode) {
            1 -> "Zoom"
            2 -> "Fill"
            else -> "Fit"
        }
        quickMenuContent.addView(makeMenuButton("Aspect Ratio  ($aspectLabel)") {
            renderMenuPage(MenuPage.ASPECT)
        })

        if (!isLiveTv) {
            quickMenuContent.addView(makeMenuButton("Playback Speed  (${currentSpeed}x)") {
                renderMenuPage(MenuPage.SPEED)
            })
        }

        if (streams.size > 1) {
            quickMenuContent.addView(makeMenuButton("Switch Stream  (${currentStreamIdx + 1}/${streams.size})") {
                renderMenuPage(MenuPage.STREAMS)
            })
        }

        quickMenuContent.addView(
            makeMenuButton("Stream Stats Overlay: ${if (showStats) "ON" else "OFF"}", highlight = showStats) {
                showStats = !showStats
                statsOverlay.visibility = if (showStats) View.VISIBLE else View.GONE
                updateStatsOverlay()
                renderMenuPage(MenuPage.ROOT)
            }
        )

        quickMenuContent.addView(makeMenuButton("Open in External Player") {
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

    private fun renderVolumeMenu() {
        val s = TankStorage.getSettings(this)
        addMenuHeader("Volume & Audio")
        val backBtn = makeMenuButton("← Back") { renderMenuPage(MenuPage.ROOT) }
        quickMenuContent.addView(backBtn)

        addMenuSectionLabel("Current Volume: $appVolumePercent%  (0–100% Soft, 105–200% Boost)")

        val up5 = makeMenuButton("+5%  Louder") {
            adjustVolume(+5)
            renderMenuPage(MenuPage.VOLUME)
        }
        quickMenuContent.addView(up5)
        quickMenuContent.addView(makeMenuButton("-5%  Quieter") {
            adjustVolume(-5)
            renderMenuPage(MenuPage.VOLUME)
        })
        quickMenuContent.addView(makeMenuButton("+15%  Boost Jump") {
            adjustVolume(+15)
            renderMenuPage(MenuPage.VOLUME)
        })
        quickMenuContent.addView(makeMenuButton("-15%  Quick Drop") {
            adjustVolume(-15)
            renderMenuPage(MenuPage.VOLUME)
        })

        addMenuSectionLabel("Presets")
        listOf(25, 50, 75, 100, 140, 180).forEach { preset ->
            val label = if (preset > 100) "$preset%  (Boost +${preset - 100}%)" else "$preset%"
            quickMenuContent.addView(
                makeMenuButton(if (appVolumePercent == preset) "✓ $label" else label, highlight = appVolumePercent == preset) {
                    appVolumePercent = preset
                    preMuteVolume = preset
                    applySoftwareVolume()
                    showVolumeHud()
                    renderMenuPage(MenuPage.VOLUME)
                }
            )
        }

        quickMenuContent.addView(makeMenuButton(if (appVolumePercent == 0) "Unmute" else "Mute (0%)") {
            toggleMute()
            renderMenuPage(MenuPage.VOLUME)
        })

        addMenuSectionLabel("Equalizer")
        quickMenuContent.addView(
            makeMenuButton(
                "Night / Dialogue Mode: ${if (s.nightMode) "ON  (-7dB Bass, +4.5dB Voice)" else "OFF"}",
                highlight = s.nightMode
            ) {
                TankStorage.updateSettings(this) { it.copy(nightMode = !it.nightMode) }
                applyNightModeEq()
                renderMenuPage(MenuPage.VOLUME)
            }
        )
        up5.requestFocus()
    }

    private fun renderSubtitleStyleMenu() {
        val s = TankStorage.getSettings(this)
        addMenuHeader("Subtitle Appearance")
        val backBtn = makeMenuButton("← Back") { renderMenuPage(MenuPage.ROOT) }
        quickMenuContent.addView(backBtn)

        var focusTarget: View = backBtn

        addMenuSectionLabel("Font Size")
        listOf(14f, 16f, 18f, 20f, 22f, 24f, 28f).forEach { sz ->
            val selected = s.subtitleSizeSp.toInt() == sz.toInt()
            val btn = makeMenuButton(if (selected) "✓ ${sz.toInt()}sp" else "${sz.toInt()}sp", highlight = selected) {
                TankStorage.updateSettings(this) { it.copy(subtitleSizeSp = sz) }
                applySubtitleStyle()
                renderMenuPage(MenuPage.SUBTITLE_STYLE)
            }
            if (selected) focusTarget = btn
            quickMenuContent.addView(btn)
        }

        addMenuSectionLabel("Text Color")
        quickMenuContent.addView(
            makeMenuButton(if (!s.subtitleYellow) "✓ Crisp White" else "Crisp White", highlight = !s.subtitleYellow) {
                TankStorage.updateSettings(this) { it.copy(subtitleYellow = false) }
                applySubtitleStyle()
                renderMenuPage(MenuPage.SUBTITLE_STYLE)
            }
        )
        quickMenuContent.addView(
            makeMenuButton(if (s.subtitleYellow) "✓ Cinema Yellow" else "Cinema Yellow", highlight = s.subtitleYellow) {
                TankStorage.updateSettings(this) { it.copy(subtitleYellow = true) }
                applySubtitleStyle()
                renderMenuPage(MenuPage.SUBTITLE_STYLE)
            }
        )

        addMenuSectionLabel("Edge & Background")
        listOf(
            0 to "Crisp Outline (No Box)",
            1 to "Drop Shadow (No Box)",
            2 to "Subtle Translucent Box"
        ).forEach { (styleId, label) ->
            val selected = s.subtitleEdgeStyle == styleId
            quickMenuContent.addView(
                makeMenuButton(if (selected) "✓ $label" else label, highlight = selected) {
                    TankStorage.updateSettings(this) { it.copy(subtitleEdgeStyle = styleId) }
                    applySubtitleStyle()
                    renderMenuPage(MenuPage.SUBTITLE_STYLE)
                }
            )
        }

        focusTarget.requestFocus()
    }

    private fun renderAspectMenu() {
        val current = TankStorage.getSettings(this).aspectMode
        addMenuHeader("Aspect Ratio")
        val backBtn = makeMenuButton("← Back") { renderMenuPage(MenuPage.ROOT) }
        quickMenuContent.addView(backBtn)

        var focusTarget: View = backBtn
        listOf(
            0 to "Fit (Original Ratio)",
            1 to "Zoom (Crop Black Bars)",
            2 to "Fill (Stretch to Screen)"
        ).forEach { (mode, label) ->
            val sel = current == mode
            val btn = makeMenuButton(if (sel) "✓ $label" else label, highlight = sel) {
                TankStorage.updateSettings(this) { it.copy(aspectMode = mode) }
                applyAspectMode()
                closeQuickMenu()
            }
            if (sel) focusTarget = btn
            quickMenuContent.addView(btn)
        }
        focusTarget.requestFocus()
    }

    private fun renderSpeedMenu() {
        addMenuHeader("Playback Speed")
        val backBtn = makeMenuButton("← Back") { renderMenuPage(MenuPage.ROOT) }
        quickMenuContent.addView(backBtn)

        var focusTarget: View = backBtn
        listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f).forEach { spd ->
            val sel = currentSpeed == spd
            val label = if (spd == 1.0f) "1.0x  (Normal)" else "${spd}x"
            val btn = makeMenuButton(if (sel) "✓ $label" else label, highlight = sel) {
                currentSpeed = spd
                player?.setPlaybackParameters(PlaybackParameters(spd))
                closeQuickMenu()
            }
            if (sel) focusTarget = btn
            quickMenuContent.addView(btn)
        }
        focusTarget.requestFocus()
    }

    private fun renderAudioMenu() {
        addMenuHeader("Audio Tracks")
        val backBtn = makeMenuButton("← Back") { renderMenuPage(MenuPage.ROOT) }
        quickMenuContent.addView(backBtn)

        val exo = player ?: return
        val groups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        var focusTarget: View = backBtn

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
                    val isAd = isAudioDescriptionOrCommentary(fmt)
                    val label = buildList {
                        add(fmt.label ?: fmt.language?.uppercase() ?: "Track ${i + 1}")
                        if (fmt.channelCount > 0) add("${fmt.channelCount}ch")
                        fmt.sampleMimeType?.substringAfter("/")?.uppercase()?.let { add(it) }
                        if (isAd) add("[AD]")
                    }.joinToString(" • ")

                    val btn = makeMenuButton(if (selected) "✓ $label" else label, highlight = selected) {
                        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            .build()
                        closeQuickMenu()
                    }
                    if (selected) focusTarget = btn
                    quickMenuContent.addView(btn)
                }
            }
        }
        focusTarget.requestFocus()
    }

    private fun renderSubtitleMenu() {
        addMenuHeader("Subtitles")
        val backBtn = makeMenuButton("← Back") { renderMenuPage(MenuPage.ROOT) }
        quickMenuContent.addView(backBtn)

        quickMenuContent.addView(makeMenuButton("Subtitle Style & Size →") {
            renderMenuPage(MenuPage.SUBTITLE_STYLE)
        })

        val exo = player ?: return
        val subsDisabled = exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        var focusTarget: View = backBtn

        val offBtn = makeMenuButton(if (subsDisabled) "✓ Off (Disabled)" else "Off (Disable Subtitles)", highlight = subsDisabled) {
            activeExternalSub = null
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            closeQuickMenu()
        }
        if (subsDisabled) focusTarget = offBtn
        quickMenuContent.addView(offBtn)

        val groups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (groups.isNotEmpty()) {
            addMenuSectionLabel("Embedded Tracks")
            groups.forEach { group ->
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    val selected = group.isTrackSelected(i) && !subsDisabled
                    val label = listOfNotNull(
                        fmt.language?.uppercase()?.takeIf { it.isNotBlank() },
                        fmt.label?.takeIf { it.isNotBlank() }
                    ).distinct().joinToString(" • ").ifBlank { "Track ${i + 1}" }

                    val btn = makeMenuButton(if (selected) "✓ $label" else label, highlight = selected) {
                        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            .build()
                        closeQuickMenu()
                    }
                    if (selected) focusTarget = btn
                    quickMenuContent.addView(btn)
                }
            }
        }

        if (externalSubs.isNotEmpty()) {
            addMenuSectionLabel("Addon Subtitles (${externalSubs.size})")
            externalSubs.take(14).forEach { sub ->
                val active = activeExternalSub?.url == sub.url && !subsDisabled
                val label = "🌐 ${sub.lang} • ${sub.addonName}"
                val btn = makeMenuButton(if (active) "✓ $label" else label, highlight = active) {
                    val curPos = exo.currentPosition
                    val curUrl = streams.getOrNull(currentStreamIdx)?.url ?: return@makeMenuButton
                    activeExternalSub = sub
                    autoTracksApplied = true
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .build()
                    exo.setMediaItem(buildMediaItem(curUrl, sub))
                    exo.seekTo(curPos)
                    exo.prepare()
                    exo.playWhenReady = true
                    Toast.makeText(this, "Loaded ${sub.lang} subtitles", Toast.LENGTH_SHORT).show()
                    closeQuickMenu()
                }
                if (active) focusTarget = btn
                quickMenuContent.addView(btn)
            }
        }

        focusTarget.requestFocus()
    }

    private fun renderStreamSwitchMenu() {
        addMenuHeader("Switch Stream")
        val backBtn = makeMenuButton("← Back") { renderMenuPage(MenuPage.ROOT) }
        quickMenuContent.addView(backBtn)

        val curPos = if (isLiveTv) 0L else (player?.currentPosition ?: 0L)
        var focusTarget: View = backBtn

        streams.forEachIndexed { idx, s ->
            val active = idx == currentStreamIdx
            val tag = if (s.tankFriendly) "✓" else "⚠"
            val label = "$tag ${s.resolution} ${s.codec} — ${s.title}".trim()
            val btn = makeMenuButton(label.take(66), highlight = active) {
                closeQuickMenu()
                startStream(idx, curPos)
            }
            if (active) focusTarget = btn
            quickMenuContent.addView(btn)
        }
        focusTarget.requestFocus()
    }

    // =========================================================================
    // Remote Key Routing (Immediate UP/DOWN Volume, Back-to-Dismiss HUD, Menu)
    // =========================================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    if (quickMenuOpen) closeQuickMenu() else openQuickMenu(MenuPage.ROOT)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    adjustVolume(+5)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    adjustVolume(-5)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_MUTE -> {
                    toggleMute()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (quickMenuOpen) {
                        if (currentMenuPage != MenuPage.ROOT) renderMenuPage(MenuPage.ROOT)
                        else closeQuickMenu()
                        return true
                    }
                    if (controllerVisible) {
                        playerView.hideController()
                        return true
                    }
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
                            adjustVolume(+5)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (!controllerVisible) {
                            adjustVolume(-5)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        if (!controllerVisible && !isLiveTv && exo.isCurrentMediaItemSeekable) {
                            exo.seekTo((exo.currentPosition + 15_000).coerceAtMost(exo.duration.coerceAtLeast(0)))
                            playerView.showController()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        if (!controllerVisible && !isLiveTv && exo.isCurrentMediaItemSeekable) {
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
                if (!isLiveTv) {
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
            "${af.channelCount}ch ${af.sampleRate}Hz (${af.sampleMimeType?.substringAfter("/")}) [${af.language ?: "und"}]"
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
            topStreamsBtn.visibility = if (streams.size > 1) View.VISIBLE else View.GONE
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
        if (isLiveTv) return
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
        runCatching { equalizer?.release() }
        equalizer = null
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
        releasePlayerOnly()
        scope.cancel()
    }
}
