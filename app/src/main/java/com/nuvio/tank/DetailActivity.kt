package com.nuvio.tank

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DetailActivity : AppCompatActivity() {

    private enum class StreamFilter(val label: String) {
        TANK_BEST("Tank Best"),
        RES_1080("1080p"),
        RES_720("720p"),
        COMPACT("Compact Size"),
        ALL("All")
    }

    private val scope = MainScope()
    private lateinit var type: String
    private lateinit var contentId: String
    private var contentName: String = ""
    private var contentPoster: String? = null
    private var contentRelease: String = ""
    private var trailerYtId: String? = null
    private var contentGenres: List<String> = emptyList()
    private var expectedRuntimeMs: Long = 0L
    private var resolvedImdbId: String? = null
    private var isAnimeTitle: Boolean = false

    private lateinit var titleTv: TextView
    private lateinit var metaBadgesRow: LinearLayout
    private lateinit var creditsTv: TextView
    private lateinit var descTv: TextView
    private lateinit var posterIv: ImageView
    private lateinit var quickPlayBtn: Button
    private lateinit var trailerBtn: Button
    private lateinit var libraryBtn: Button
    private lateinit var seasonBtn: Button
    private lateinit var epPreviewTv: TextView
    private lateinit var episodeRecycler: RecyclerView
    private lateinit var streamStatusTv: TextView
    private lateinit var addonFilterScroll: HorizontalScrollView
    private lateinit var addonFilterRow: LinearLayout
    private lateinit var streamRecycler: RecyclerView

    private val filterButtons = mutableMapOf<StreamFilter, Button>()
    private var activeFilter = StreamFilter.TANK_BEST
    private var activeAddonFilter: String? = null

    private var allEpisodes: List<EpisodeItem> = emptyList()
    private var seasons: List<Int> = emptyList()
    private var seasonIdx = 0
    private var allStreams: List<StreamItem> = emptyList()
    private var visibleStreams: List<StreamItem> = emptyList()
    private var isFetchingStreams = false
    private var pendingAutoPlay = false

    private var selectedVideoId: String = ""
    private var selectedEpisode: EpisodeItem? = null
    private var epProgressMap: Map<String, WatchProgress> = emptyMap()

    private val episodeAdapter = EpisodeAdapter(
        onFocus = { ep -> updateEpisodePreview(ep) },
        onClick = { ep ->
            pendingAutoPlay = false
            selectedEpisode = ep
            selectedVideoId = ep.id
            updateQuickPlayLabel()
            loadStreams(ep.id, "S${ep.season}E${ep.episode} • ${ep.title}")
        }
    )

    private val streamAdapter = StreamAdapter { visibleIdx ->
        launchStream(visibleStreams, visibleIdx)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        type = intent.getStringExtra("type") ?: "movie"
        contentId = intent.getStringExtra("id") ?: ""
        contentName = intent.getStringExtra("name") ?: "Details"
        contentPoster = intent.getStringExtra("poster")
        selectedVideoId = contentId

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(ThemeColors.BG_ROOT)
            val p = UiHelpers.dp(context, 20)
            setPadding(p, UiHelpers.dp(context, 16), p, UiHelpers.dp(context, 16))
        }

        // Left Column: Poster, Metadata, Credits, Actions, Seasons & Episodes
        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.46f)
                .apply { rightMargin = UiHelpers.dp(context, 18) }
        }

        val headerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        posterIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(ThemeColors.BG_SURFACE)
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(context, 96),
                UiHelpers.dp(context, 144)
            ).apply { rightMargin = UiHelpers.dp(context, 14) }
            load(contentPoster) { size(220, 330) }
        }

        val metaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        titleTv = TextView(this).apply {
            text = contentName
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        metaBadgesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiHelpers.dp(context, 5)
                bottomMargin = UiHelpers.dp(context, 5)
            }
        }

        creditsTv = TextView(this).apply {
            setTextColor(ThemeColors.TEXT_MUTED)
            textSize = 10.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            setPadding(0, 0, 0, UiHelpers.dp(context, 4))
        }

        descTv = TextView(this).apply {
            text = "Loading details..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
        }

        metaCol.addView(titleTv)
        metaCol.addView(metaBadgesRow)
        metaCol.addView(creditsTv)
        metaCol.addView(descTv)

        headerRow.addView(posterIv)
        headerRow.addView(metaCol)
        leftCol.addView(headerRow)

        // Action Buttons Row (horizontally scrollable so buttons never clip)
        val actionScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiHelpers.dp(context, 11)
                bottomMargin = UiHelpers.dp(context, 9)
            }
        }
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        quickPlayBtn = Button(this).apply {
            text = "Play Best"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
            setOnClickListener {
                when {
                    visibleStreams.isNotEmpty() -> launchBestWithPreflight(visibleStreams)
                    allStreams.isNotEmpty() -> launchBestWithPreflight(allStreams)
                    isFetchingStreams -> {
                        pendingAutoPlay = true
                        text = "Starting when ready..."
                        UiHelpers.showQuickToast(this@DetailActivity, "Queued — starting best stream as soon as it loads (Back to cancel)")
                    }
                    else -> UiHelpers.showQuickToast(this@DetailActivity, "Select an episode or wait for streams")
                }
            }
        }

        trailerBtn = Button(this).apply {
            text = "▶ Trailer"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            visibility = View.GONE
            val h = UiHelpers.dp(context, 11)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
            setOnClickListener { playTrailer() }
        }

        libraryBtn = Button(this).apply {
            text = if (TankStorage.isInLibrary(this@DetailActivity, contentId)) "✓ Library" else "+ Library"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 11)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
            setOnClickListener {
                val added = TankStorage.toggleLibrary(
                    this@DetailActivity,
                    LibraryEntry(contentId, type, contentName, contentPoster, contentRelease)
                )
                text = if (added) "✓ Library" else "+ Library"
                UiHelpers.showQuickToast(
                    this@DetailActivity,
                    if (added) "Added to Library" else "Removed from Library"
                )
            }
        }

        val moreBtn = Button(this).apply {
            text = "More ▾"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 11)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            setOnClickListener { showMoreActions(this) }
        }

        actionRow.addView(quickPlayBtn)
        actionRow.addView(trailerBtn)
        actionRow.addView(libraryBtn)
        actionRow.addView(moreBtn)
        actionScroll.addView(actionRow)
        leftCol.addView(actionScroll)

        // Direct Season Picker + Episode Preview (for Series)
        seasonBtn = Button(this).apply {
            text = "Season 1"
            isAllCaps = false
            setTextColor(ThemeColors.ACCENT)
            textSize = 12.5f
            background = UiHelpers.focusableBg(context)
            visibility = View.GONE
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 6) }
            setOnClickListener {
                if (seasons.isNotEmpty()) {
                    val labels = seasons.map { s ->
                        val count = allEpisodes.count { it.season == s }
                        "Season $s  ($count episodes)"
                    }
                    UiHelpers.showTvPickerDialog(
                        context = this@DetailActivity,
                        title = "Select Season",
                        options = labels,
                        selectedIndex = seasonIdx,
                        restoreFocusTo = this
                    ) { picked ->
                        seasonIdx = picked
                        renderSeason()
                    }
                }
            }
        }
        leftCol.addView(seasonBtn)

        epPreviewTv = TextView(this).apply {
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            setPadding(UiHelpers.dp(context, 2), 0, 0, UiHelpers.dp(context, 6))
        }
        leftCol.addView(epPreviewTv)

        episodeRecycler = TvSafeRecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity)
            adapter = episodeAdapter
            trapRightEdge = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        leftCol.addView(episodeRecycler)

        // Right Column: Stream Filter Pills + Stream List
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.54f)
        }

        streamStatusTv = TextView(this).apply {
            text = "Streams"
            setTextColor(ThemeColors.ACCENT)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 6))
        }
        rightCol.addView(streamStatusTv)

        addonFilterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 6) }
        }
        addonFilterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addonFilterScroll.addView(addonFilterRow)
        rightCol.addView(addonFilterScroll)

        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }
        val filterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        StreamFilter.values().forEach { filter ->
            val btn = Button(this).apply {
                text = filter.label
                isAllCaps = false
                textSize = 11f
                isFocusable = true
                val h = UiHelpers.dp(context, 10)
                val v = UiHelpers.dp(context, 5)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(context, 6) }
                setOnClickListener {
                    activeFilter = filter
                    applyStreamFilter()
                }
            }
            filterButtons[filter] = btn
            filterRow.addView(btn)
        }
        filterScroll.addView(filterRow)
        rightCol.addView(filterScroll)
        updateFilterButtonStyles()

        streamRecycler = TvSafeRecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity)
            adapter = streamAdapter
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        rightCol.addView(streamRecycler)

        root.addView(leftCol)
        root.addView(rightCol)
        setContentView(root)

        loadDetails()
    }

    override fun onResume() {
        super.onResume()
        epProgressMap = TankStorage.getProgressMapForContent(this, contentId)
        updateQuickPlayLabel()
        if (seasons.isNotEmpty()) renderSeason()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && pendingAutoPlay) {
            pendingAutoPlay = false
            updateQuickPlayLabel()
            UiHelpers.showQuickToast(this, "Auto-play cancelled")
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val delta = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 5 else -5
            val updated = TankStorage.updateSettings(this) {
                it.copy(appVolumePercent = (it.appVolumePercent + delta).coerceIn(0, 200))
            }
            UiHelpers.showQuickToast(this, "Default App Volume: ${updated.appVolumePercent}%")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun showMoreActions(anchor: View) {
        val opts = mutableListOf("Mark as Watched")
        val hasProgress = TankStorage.getProgressForContent(this, contentId) != null
        if (hasProgress) opts.add("Remove from Continue Watching")
        val primaryGenre = contentGenres.firstOrNull()
        if (!primaryGenre.isNullOrBlank()) opts.add("Browse More $primaryGenre")

        UiHelpers.showTvPickerDialog(
            context = this,
            title = contentName,
            options = opts,
            selectedIndex = -1,
            restoreFocusTo = anchor
        ) { idx ->
            when (opts[idx]) {
                "Mark as Watched" -> {
                    val ep = selectedEpisode
                    TankStorage.markContentWatched(
                        context = this,
                        contentId = contentId,
                        type = type,
                        name = contentName,
                        poster = contentPoster,
                        videoId = selectedVideoId,
                        season = ep?.season ?: 0,
                        episode = ep?.episode ?: 0,
                        episodeTitle = ep?.title ?: ""
                    )
                    epProgressMap = TankStorage.getProgressMapForContent(this, contentId)
                    if (seasons.isNotEmpty()) renderSeason()
                    updateQuickPlayLabel()
                    UiHelpers.showQuickToast(this, "Marked as watched")
                }
                "Remove from Continue Watching" -> {
                    TankStorage.removeContinueWatching(this, contentId)
                    updateQuickPlayLabel()
                    UiHelpers.showQuickToast(this, "Removed from Continue Watching")
                }
                else -> {
                    if (!primaryGenre.isNullOrBlank()) {
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                .putExtra("open_browse_type", type)
                                .putExtra("open_browse_genre", primaryGenre)
                        )
                        finish()
                    }
                }
            }
        }
    }

    private fun updateQuickPlayLabel() {
        if (pendingAutoPlay) {
            quickPlayBtn.text = "Starting when ready..."
            return
        }
        val saved = TankStorage.getProgressForContent(this, contentId)
        val ep = selectedEpisode
        quickPlayBtn.text = when {
            ep != null && saved != null && saved.videoId == ep.id && !saved.isCompleted ->
                "Resume S${ep.season}E${ep.episode}"
            ep != null ->
                "Play S${ep.season}E${ep.episode}"
            saved != null && !saved.isCompleted ->
                "Resume (${UiHelpers.formatDurationMs(saved.positionMs)})"
            else -> "Play Best"
        }
    }

    private fun updateEpisodePreview(ep: EpisodeItem) {
        val datePart = ep.released.take(10).takeIf { it.length == 10 }
        val text = listOfNotNull(
            datePart?.let { "Aired $it" },
            ep.overview.takeIf { it.isNotBlank() }
        ).joinToString("  •  ")
        if (text.isNotBlank()) {
            epPreviewTv.text = text
            epPreviewTv.visibility = View.VISIBLE
        } else {
            epPreviewTv.visibility = View.GONE
        }
    }

    private fun loadDetails() {
        epProgressMap = TankStorage.getProgressMapForContent(this, contentId)
        updateQuickPlayLabel()

        scope.launch {
            val detail = AddonEngine.fetchMeta(this@DetailActivity, type, contentId)
            if (detail != null) {
                contentName = detail.meta.name
                contentRelease = detail.meta.releaseInfo
                contentGenres = detail.meta.genres
                expectedRuntimeMs = AddonEngine.parseRuntimeMs(detail.meta.runtime)
                resolvedImdbId = detail.meta.imdbId
                isAnimeTitle = MediaClassifier.isAnime(detail.meta)
                trailerYtId = detail.meta.trailerYtId
                // Keep synced Continue Watching title/poster fresh if opened from a tmdb: cloud item
                TankStorage.updateWatchProgressMeta(this@DetailActivity, contentId, contentName, detail.meta.poster)
                if (!trailerYtId.isNullOrBlank()) {
                    trailerBtn.visibility = View.VISIBLE
                    trailerBtn.setOnFocusChangeListener { _, hasFocus ->
                        if (hasFocus) trailerYtId?.let { YouTubeStreamPrefetcher.onVideoFocused(this@DetailActivity, it) }
                    }
                }

                detail.meta.poster?.let {
                    contentPoster = it
                    posterIv.load(it) { size(220, 330) }
                }
                titleTv.text = detail.meta.name
                descTv.text = detail.meta.description.ifBlank { "No synopsis available." }

                val creditParts = buildList {
                    if (detail.meta.director.isNotBlank()) add("Dir: ${detail.meta.director}")
                    if (detail.meta.cast.isNotEmpty()) add("Cast: ${detail.meta.cast.take(4).joinToString(", ")}")
                }
                if (creditParts.isNotEmpty()) {
                    creditsTv.text = creditParts.joinToString("  •  ")
                    creditsTv.visibility = View.VISIBLE
                }

                metaBadgesRow.removeAllViews()
                fun addChip(text: String, bg: Int = ThemeColors.BG_SURFACE, fg: Int = ThemeColors.TEXT_SECONDARY) {
                    if (text.isBlank()) return
                    val chip = UiHelpers.makeBadge(this@DetailActivity, text, bg, fg).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { rightMargin = UiHelpers.dp(context, 6) }
                    }
                    metaBadgesRow.addView(chip)
                }
                addChip(detail.meta.releaseInfo)
                if (detail.meta.imdbRating.isNotBlank()) {
                    addChip("★ ${detail.meta.imdbRating}", ThemeColors.BADGE_WARN, ThemeColors.BADGE_WARN_TEXT)
                }
                addChip(detail.meta.runtime)
                detail.meta.genres.take(2).forEach { addChip(it, ThemeColors.BADGE_INFO, ThemeColors.BADGE_INFO_TEXT) }

                if (MediaClassifier.isSeriesLike(type, detail.episodes.isNotEmpty()) && detail.episodes.isNotEmpty()) {
                    allEpisodes = detail.episodes
                    seasons = allEpisodes.map { it.season }.distinct().sorted()

                    val saved = TankStorage.getProgressForContent(this@DetailActivity, contentId)
                    val targetEp = resolveStartingEpisode(saved, allEpisodes)
                    seasonIdx = seasons.indexOf(targetEp.season).coerceAtLeast(0)

                    seasonBtn.visibility = View.VISIBLE
                    episodeRecycler.visibility = View.VISIBLE
                    renderSeason()

                    selectedEpisode = targetEp
                    selectedVideoId = targetEp.id
                    updateEpisodePreview(targetEp)
                    updateQuickPlayLabel()
                    loadStreams(targetEp.id, "S${targetEp.season}E${targetEp.episode} • ${targetEp.title}")
                } else {
                    loadStreams(contentId, detail.meta.name)
                }
            } else {
                descTv.text = "Could not load metadata."
                if (type == "movie") loadStreams(contentId, contentName)
            }
        }
    }

    private fun resolveStartingEpisode(saved: WatchProgress?, eps: List<EpisodeItem>): EpisodeItem {
        if (saved == null) return eps.first()
        val idx = eps.indexOfFirst { it.id == saved.videoId }
        if (idx < 0) return eps.first()
        return if (saved.isCompleted && idx + 1 < eps.size) eps[idx + 1] else eps[idx]
    }

    private fun renderSeason() {
        val s = seasons[seasonIdx]
        seasonBtn.text = "Season $s of ${seasons.size}  ▾"
        episodeAdapter.submit(allEpisodes.filter { it.season == s }, epProgressMap)
    }

    private fun updateFilterButtonStyles() {
        filterButtons.forEach { (filter, btn) ->
            val sel = filter == activeFilter
            btn.setTextColor(if (sel) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
            btn.background = UiHelpers.focusableBg(
                this,
                normalColor = if (sel) ThemeColors.ACCENT_DIM else ThemeColors.BG_SURFACE,
                radiusDp = 6
            )
        }
    }

    private fun rebuildAddonFilterChips() {
        addonFilterRow.removeAllViews()
        val addonNames = allStreams.map { it.addonName }.distinct()
        if (addonNames.size <= 1) {
            addonFilterScroll.visibility = View.GONE
            activeAddonFilter = null
            return
        }
        addonFilterScroll.visibility = View.VISIBLE

        val tabs: List<Pair<String?, String>> =
            listOf(null to "All (${allStreams.size})") +
                addonNames.map { name -> name to "$name (${allStreams.count { it.addonName == name }})" }

        tabs.forEach { (key, label) ->
            val sel = activeAddonFilter == key
            addonFilterRow.addView(Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 11f
                setTextColor(if (sel) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
                background = UiHelpers.focusableBg(
                    this@DetailActivity,
                    normalColor = if (sel) ThemeColors.ACCENT_DIM else ThemeColors.BG_RAIL,
                    radiusDp = 6
                )
                isFocusable = true
                val h = UiHelpers.dp(context, 10)
                val v = UiHelpers.dp(context, 4)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(context, 6) }
                setOnClickListener {
                    activeAddonFilter = key
                    rebuildAddonFilterChips()
                    applyStreamFilter()
                }
            })
        }
    }

    private fun applyStreamFilter(requestListFocus: Boolean = false) {
        updateFilterButtonStyles()
        val byAddon = if (activeAddonFilter == null) {
            allStreams
        } else {
            allStreams.filter { it.addonName == activeAddonFilter }
        }
        val filtered = when (activeFilter) {
            StreamFilter.TANK_BEST -> {
                val friendly = byAddon.filter { it.tankFriendly }
                friendly.ifEmpty { byAddon }
            }
            StreamFilter.RES_1080 -> byAddon.filter { it.resolution == "1080p" }
            StreamFilter.RES_720 -> byAddon.filter { it.resolution == "720p" }
            StreamFilter.COMPACT -> byAddon
                .filter { !it.url.isNullOrBlank() || !it.ytId.isNullOrBlank() }
                .sortedWith(
                    compareByDescending<StreamItem> { it.tankFriendly }
                        .thenBy { if (it.sizeBytes > 0L) it.sizeBytes else Long.MAX_VALUE }
                )
            StreamFilter.ALL -> byAddon
        }
        visibleStreams = filtered
        streamAdapter.submit(visibleStreams)

        val ep = selectedEpisode
        val label = if (ep != null) "S${ep.season}E${ep.episode}" else contentName
        streamStatusTv.text = when {
            allStreams.isEmpty() -> "No streams returned for $label."
            visibleStreams.isEmpty() -> "0 streams match ${activeFilter.label} (${allStreams.size} total)"
            else -> "${visibleStreams.size} of ${allStreams.size} streams • ${activeFilter.label} • $label"
        }
        if (requestListFocus && visibleStreams.isNotEmpty()) {
            streamRecycler.requestFocus()
        }
    }

    private fun loadStreams(videoId: String, label: String) {
        val addons = TankStorage.getAddons(this)
            .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA && it.hasStreams }
        if (addons.isEmpty()) {
            streamStatusTv.text = "No stream addons installed — go to Settings → Accounts, QR & Addons."
            return
        }
        isFetchingStreams = true
        activeAddonFilter = null
        addonFilterScroll.visibility = View.GONE
        streamStatusTv.text = "Fetching streams for $label..."
        allStreams = emptyList()
        visibleStreams = emptyList()
        streamAdapter.submit(emptyList())

        val ep = selectedEpisode
        val imdbLookupId = resolvedImdbId?.takeIf { it.startsWith("tt", ignoreCase = true) }?.let { tt ->
            if (MediaClassifier.isSeriesLike(type, allEpisodes.isNotEmpty()) && ep != null && ep.season > 0 && ep.episode > 0) "$tt:${ep.season}:${ep.episode}"
            else tt
        }

        scope.launch {
            val streams = AddonEngine.fetchStreams(
                context = this@DetailActivity,
                type = type,
                videoId = videoId,
                preferredImdbVideoId = imdbLookupId,
                isAnimeTitle = isAnimeTitle
            )
            isFetchingStreams = false
            allStreams = streams
            rebuildAddonFilterChips()
            applyStreamFilter(requestListFocus = !pendingAutoPlay)

            if (pendingAutoPlay) {
                pendingAutoPlay = false
                updateQuickPlayLabel()
                val targetList = visibleStreams.ifEmpty { allStreams }
                if (targetList.isNotEmpty()) {
                    launchBestWithPreflight(targetList)
                } else {
                    UiHelpers.showQuickToast(this@DetailActivity, "No playable streams found")
                }
            }
        }
    }

    private fun playTrailer() {
        val ytId = trailerYtId ?: return
        val cached = YouTubeStreamPrefetcher.peekFresh(ytId)
        if (cached != null && cached.streams.isNotEmpty()) {
            val sessionId = PlaybackSessionStore.put(
                streams = cached.streams,
                externalSubs = cached.subtitles,
                youtubeVideoId = cached.videoId,
                relatedYouTubeVideos = cached.relatedVideos
            )
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("sessionId", sessionId)
                    .putExtra("contentId", "yt_${cached.videoId}")
                    .putExtra("type", "youtube")
                    .putExtra("contentName", "$contentName — Trailer")
                    .putExtra("displayTitle", "Trailer • $contentName")
                    .putExtra("isLiveTv", cached.isLive)
                    .putExtra("streamIndex", 0)
            )
            return
        }
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("contentId", "yt_$ytId")
                .putExtra("type", "youtube")
                .putExtra("contentName", "$contentName — Trailer")
                .putExtra("displayTitle", "Trailer • $contentName")
                .putExtra("pendingYoutubeVideoId", ytId)
                .putExtra("pendingYoutubeThumb", contentPoster ?: "https://i.ytimg.com/vi/$ytId/hqdefault.jpg")
        )
    }

    private fun launchBestWithPreflight(streamList: List<StreamItem>) {
        if (streamList.size <= 1) {
            launchStream(streamList, 0)
            return
        }
        UiHelpers.showQuickToast(this, "Checking top streams...")
        scope.launch {
            val bestIdx = AddonEngine.probeFirstAliveStreamIndex(streamList, maxCandidates = 3)
            if (bestIdx > 0) {
                UiHelpers.showQuickToast(this@DetailActivity, "Skipped dead link — starting stream #${bestIdx + 1}")
            }
            launchStream(streamList, bestIdx)
        }
    }

    private fun launchStream(streamList: List<StreamItem>, index: Int) {
        val stream = streamList.getOrNull(index) ?: return

        if (stream.url.isNullOrBlank() && !stream.ytId.isNullOrBlank()) {
            val ytId = stream.ytId
            val cached = YouTubeStreamPrefetcher.peekFresh(ytId)
            if (cached != null && cached.streams.isNotEmpty()) {
                val sessionId = PlaybackSessionStore.put(
                    streams = cached.streams,
                    externalSubs = cached.subtitles,
                    youtubeVideoId = cached.videoId,
                    relatedYouTubeVideos = cached.relatedVideos
                )
                startActivity(
                    Intent(this, PlayerActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra("sessionId", sessionId)
                        .putExtra("contentId", contentId)
                        .putExtra("type", "youtube")
                        .putExtra("contentName", contentName)
                        .putExtra("displayTitle", cached.title)
                        .putExtra("isLiveTv", cached.isLive)
                        .putExtra("streamIndex", 0)
                )
            } else {
                startActivity(
                    Intent(this, PlayerActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra("contentId", contentId)
                        .putExtra("type", "youtube")
                        .putExtra("contentName", contentName)
                        .putExtra("displayTitle", contentName)
                        .putExtra("pendingYoutubeVideoId", ytId)
                        .putExtra("pendingYoutubeThumb", contentPoster ?: "https://i.ytimg.com/vi/$ytId/hqdefault.jpg")
                )
            }
            return
        }

        val targetUrl = stream.url ?: stream.externalUrl
        if (targetUrl.isNullOrBlank()) {
            UiHelpers.showQuickToast(
                this,
                "P2P torrent streams aren't supported. Use HTTP/Debrid streams (AIOStreams, TorBox, RD).",
                long = true
            )
            return
        }

        val settings = TankStorage.getSettings(this)
        if (settings.useExternalPlayer) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(targetUrl), "video/*")
                putExtra("title", contentName)
            }
            runCatching { startActivity(intent) }.onFailure {
                UiHelpers.showQuickToast(this, "No external video player (e.g. VLC) installed", long = true)
            }
            return
        }

        val savedPos = if (MediaClassifier.isSeriesLike(type, allEpisodes.isNotEmpty())) {
            epProgressMap[selectedVideoId]?.takeUnless { it.isCompleted }?.positionMs ?: 0L
        } else {
            TankStorage.getProgressForContent(this, contentId)?.takeUnless { it.isCompleted }?.positionMs ?: 0L
        }

        val ep = selectedEpisode
        val displayTitle = if (ep != null) "$contentName — S${ep.season}E${ep.episode}: ${ep.title}" else contentName

        val sessionId = PlaybackSessionStore.put(
            streams = streamList,
            episodes = allEpisodes
        )

        startActivity(
            Intent(this, PlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("sessionId", sessionId)
                .putExtra("contentId", contentId)
                .putExtra("type", type)
                .putExtra("contentName", contentName)
                .putExtra("contentPoster", contentPoster)
                .putExtra("videoId", selectedVideoId)
                .putExtra("displayTitle", displayTitle)
                .putExtra("season", ep?.season ?: 0)
                .putExtra("episode", ep?.episode ?: 0)
                .putExtra("episodeTitle", ep?.title ?: "")
                .putExtra("resumePosMs", savedPos)
                .putExtra("expectedRuntimeMs", expectedRuntimeMs)
                .putExtra("imdbId", resolvedImdbId ?: "")
                .putExtra("isAnime", isAnimeTitle)
                .putExtra("streamIndex", index)
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private class EpisodeAdapter(
        private val onFocus: (EpisodeItem) -> Unit,
        private val onClick: (EpisodeItem) -> Unit
    ) : RecyclerView.Adapter<EpisodeAdapter.VH>() {

        private var items: List<EpisodeItem> = emptyList()
        private var progress: Map<String, WatchProgress> = emptyMap()

        fun submit(newItems: List<EpisodeItem>, progMap: Map<String, WatchProgress>) {
            items = newItems
            progress = progMap
            notifyDataSetChanged()
        }

        class VH(val row: LinearLayout, val title: TextView, val badge: TextView) :
            RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 10)
                setPadding(p, UiHelpers.dp(ctx, 9), p, UiHelpers.dp(ctx, 9))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 6) }
            }
            val title = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 12.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val badge = TextView(ctx).apply {
                textSize = 11f
                setTextColor(ThemeColors.ACCENT)
                setPadding(UiHelpers.dp(ctx, 8), 0, 0, 0)
            }
            row.addView(title)
            row.addView(badge)
            return VH(row, title, badge)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ep = items[position]
            holder.title.text = "E${ep.episode}  •  ${ep.title}"
            val w = progress[ep.id]
            holder.badge.text = when {
                w == null -> ""
                w.isCompleted -> "✓ Watched"
                w.progressPercent > 0 -> "${w.progressPercent}%"
                else -> ""
            }
            holder.row.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) onFocus(ep)
            }
            holder.row.setOnClickListener { onClick(ep) }
        }
    }

    private class StreamAdapter(
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<StreamAdapter.VH>() {

        private var items: List<StreamItem> = emptyList()

        fun submit(newItems: List<StreamItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        class VH(
            val card: LinearLayout,
            val badgeRow: LinearLayout,
            val badgePool: List<TextView>,
            val titleTv: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 10)
                setPadding(p, UiHelpers.dp(ctx, 9), p, UiHelpers.dp(ctx, 9))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 7) }
            }
            val badgeRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 5) }
            }
            val badgePool = List(8) {
                UiHelpers.makeBadge(ctx, "", ThemeColors.BG_RAIL, ThemeColors.TEXT_PRIMARY).apply {
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = UiHelpers.dp(ctx, 5) }
                }.also { badgeRow.addView(it) }
            }
            val titleTv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(badgeRow)
            card.addView(titleTv)
            return VH(card, badgeRow, badgePool, titleTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = items[position]
            var badgeIdx = 0

            fun addTag(label: String, bg: Int, fg: Int) {
                if (label.isBlank() || badgeIdx >= holder.badgePool.size) return
                val tv = holder.badgePool[badgeIdx++]
                tv.text = label
                tv.setTextColor(fg)
                (tv.background as? android.graphics.drawable.GradientDrawable)?.setColor(bg)
                tv.visibility = View.VISIBLE
            }

            if (s.isLastUsed) {
                addTag("★ Last Used", ThemeColors.ACCENT_DIM, ThemeColors.ACCENT)
            }
            if (s.tankFriendly) {
                addTag("✓ Tank OK", ThemeColors.BADGE_GOOD, ThemeColors.BADGE_GOOD_TEXT)
            } else {
                addTag(
                    "⚠ ${s.compatNote.ifBlank { "Heavy" }}",
                    ThemeColors.BADGE_WARN,
                    ThemeColors.BADGE_WARN_TEXT
                )
            }
            if (s.trashTier.isNotBlank()) {
                val warn = s.trashTier.startsWith("⚠")
                addTag(
                    s.trashTier,
                    if (warn) ThemeColors.DANGER else ThemeColors.BADGE_INFO,
                    if (warn) Color.WHITE else ThemeColors.BADGE_INFO_TEXT
                )
            }
            if (s.languageBadge.isNotBlank()) {
                val isWarn = s.languageBadge.startsWith("⚠")
                addTag(
                    s.languageBadge,
                    if (isWarn) ThemeColors.DANGER else ThemeColors.BADGE_GOOD,
                    if (isWarn) Color.WHITE else ThemeColors.BADGE_GOOD_TEXT
                )
            }
            addTag(s.resolution, ThemeColors.BADGE_INFO, ThemeColors.BADGE_INFO_TEXT)
            addTag(s.codec, ThemeColors.BG_RAIL, ThemeColors.TEXT_PRIMARY)
            addTag(s.audio, ThemeColors.BG_RAIL, ThemeColors.TEXT_SECONDARY)
            addTag(s.sizeText, ThemeColors.BG_RAIL, ThemeColors.ACCENT)

            for (i in badgeIdx until holder.badgePool.size) {
                holder.badgePool[i].visibility = View.GONE
            }

            holder.titleTv.text = "[${s.addonName}] ${s.title}"
            holder.card.setOnClickListener { onClick(position) }
        }
    }
}
