package com.nuvio.tank

import android.app.ActivityManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.Coil
import coil.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class MainActivity : AppCompatActivity() {

    private enum class Section(val label: String) {
        HOME("Home"),
        MOVIES("Movies"),
        SERIES("Series"),
        LIVE_TV("Live TV"),
        CALENDAR("Calendar"),
        YOUTUBE("YouTube"),
        SEARCH("Search"),
        LIBRARY("Library"),
        ADDONS("Account & Addons"),
        SETTINGS("Settings")
    }

    private val scope = MainScope()
    private var loadJob: Job? = null
    private var server: PhoneConfigServer? = null
    private var serverIp: String = "check-wifi"
    private var serverStatus: String = "Starting..."

    private var activeSection = Section.HOME
    private val navButtons = mutableMapOf<Section, Button>()
    private lateinit var contentHost: FrameLayout

    private val adbAddonReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val rawUrl = intent.getStringExtra("url") ?: return
            installAddonUrl(rawUrl)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(ThemeColors.BG_ROOT)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Scrollable Left Navigation Rail (never clips on any TV resolution)
        val railScroll = ScrollView(this).apply {
            setBackgroundColor(ThemeColors.BG_RAIL)
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(context, 168),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padH = UiHelpers.dp(context, 10)
            val padV = UiHelpers.dp(context, 14)
            setPadding(padH, padV, padH, padV)
        }

        val brand = TextView(this).apply {
            text = "NUVIO"
            setTextColor(ThemeColors.ACCENT)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(UiHelpers.dp(context, 10), 0, 0, UiHelpers.dp(context, 1))
        }
        val subBrand = TextView(this).apply {
            text = "TANK v0.3"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 9.5f
            setPadding(UiHelpers.dp(context, 10), 0, 0, UiHelpers.dp(context, 12))
        }
        rail.addView(brand)
        rail.addView(subBrand)

        Section.values().forEach { section ->
            val btn = Button(this).apply {
                text = section.label
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 12.5f
                isFocusable = true
                val h = UiHelpers.dp(context, 10)
                val v = UiHelpers.dp(context, 7)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(context, 4) }
                setOnClickListener { switchSection(section) }
            }
            navButtons[section] = btn
            rail.addView(btn)
        }

        railScroll.addView(rail)

        val divider = View(this).apply {
            setBackgroundColor(ThemeColors.BORDER_NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(context, 1),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        root.addView(railScroll)
        root.addView(divider)
        root.addView(contentHost)
        setContentView(root)

        ContextCompat.registerReceiver(
            this,
            adbAddonReceiver,
            IntentFilter("com.nuvio.tank.ADD_ADDON"),
            ContextCompat.RECEIVER_EXPORTED
        )

        startConfigServer()

        // Background manifest refresh & optional Nuvio cloud sync on startup
        scope.launch(Dispatchers.IO) {
            if (TankStorage.getAccountSession(this@MainActivity) != null) {
                NuvioCloudSync.syncAllSync(this@MainActivity)
            } else {
                TankStorage.refreshAddonManifests(this@MainActivity)
            }
        }

        switchSection(Section.HOME)
        navButtons[Section.HOME]?.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        if (activeSection == Section.HOME || activeSection == Section.LIBRARY) {
            renderCurrentSection()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val focused = currentFocus
            val inRail = navButtons.values.any { it === focused }
            if (!inRail) {
                navButtons[activeSection]?.requestFocus()
                return true
            }
            if (activeSection != Section.HOME) {
                switchSection(Section.HOME)
                navButtons[Section.HOME]?.requestFocus()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun switchSection(section: Section) {
        activeSection = section
        updateRailStyles()
        renderCurrentSection()
    }

    private fun updateRailStyles() {
        navButtons.forEach { (sec, btn) ->
            val active = sec == activeSection
            btn.background = UiHelpers.navItemBg(this, active)
            btn.setTextColor(if (active) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
            btn.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun renderCurrentSection() {
        loadJob?.cancel()
        contentHost.removeAllViews()
        when (activeSection) {
            Section.HOME -> renderHome()
            Section.MOVIES -> renderBrowseGrid("movie")
            Section.SERIES -> renderBrowseGrid("series")
            Section.LIVE_TV -> renderLiveTv()
            Section.CALENDAR -> renderCalendar()
            Section.YOUTUBE -> renderYouTube()
            Section.SEARCH -> renderSearch()
            Section.LIBRARY -> renderLibrary()
            Section.ADDONS -> renderAddons()
            Section.SETTINGS -> renderSettings()
        }
    }

    // =========================================================================
    // HOME: Hero Bar + Horizontal Carousels
    // =========================================================================

    private data class HomeRow(val title: String, val items: List<RowCard>)
    private data class RowCard(val meta: MetaItem, val progress: WatchProgress? = null)

    private fun renderHome() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        val heroBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiHelpers.roundedBg(
                context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 10
            )
            val p = UiHelpers.dp(context, 12)
            setPadding(p, UiHelpers.dp(context, 10), p, UiHelpers.dp(context, 10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 12) }
        }

        val heroTitle = TextView(this).apply {
            text = "Welcome to Nuvio Tank"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val heroMeta = TextView(this).apply {
            text = "Use D-pad to browse • Press OK to open details"
            setTextColor(ThemeColors.ACCENT)
            textSize = 11.5f
            setPadding(0, UiHelpers.dp(context, 2), 0, UiHelpers.dp(context, 3))
        }
        val heroDesc = TextView(this).apply {
            text = "Loading catalogs..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        heroBox.addView(heroTitle)
        heroBox.addView(heroMeta)
        heroBox.addView(heroDesc)

        val rowsRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            setItemViewCacheSize(6)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val rowsAdapter = HomeRowsAdapter(
            onFocus = { card ->
                heroTitle.text = card.meta.name
                val metaParts = buildList {
                    add(if (card.meta.type == "series") "Series" else "Movie")
                    if (card.meta.releaseInfo.isNotBlank()) add(card.meta.releaseInfo)
                    if (card.meta.imdbRating.isNotBlank()) add("IMDb ${card.meta.imdbRating}")
                    card.progress?.let { w ->
                        if (w.season > 0) add("Resume S${w.season}E${w.episode} (${w.progressPercent}%)")
                        else add("Resume ${UiHelpers.formatDurationMs(w.positionMs)} (${w.progressPercent}%)")
                    }
                }
                heroMeta.text = metaParts.joinToString("  •  ")
                heroDesc.text = card.meta.description.ifBlank { "Press OK to view details and load streams." }
            },
            onClick = { card -> openDetail(card.meta) }
        )
        rowsRecycler.adapter = rowsAdapter

        container.addView(heroBox)
        container.addView(rowsRecycler)
        contentHost.addView(container)

        loadJob = scope.launch {
            val rows = mutableListOf<HomeRow>()

            val cw = TankStorage.getContinueWatching(this@MainActivity).filterNot { it.isCompleted }
            if (cw.isNotEmpty()) {
                rows.add(HomeRow("Continue Watching", cw.map { w ->
                    RowCard(MetaItem(w.contentId, w.type, w.name, w.poster), w)
                }))
            }

            val lib = TankStorage.getLibrary(this@MainActivity)
            if (lib.isNotEmpty()) {
                rows.add(HomeRow("My Library", lib.map { l ->
                    RowCard(MetaItem(l.id, l.type, l.name, l.poster, releaseInfo = l.releaseInfo))
                }))
            }

            if (rows.isNotEmpty()) rowsAdapter.submit(rows.toList())

            val moviesDef = async { AddonEngine.fetchCatalog("movie") }
            val seriesDef = async { AddonEngine.fetchCatalog("series") }
            val movies = moviesDef.await().take(20)
            val series = seriesDef.await().take(20)

            if (movies.isNotEmpty()) rows.add(HomeRow("Popular Movies", movies.map { RowCard(it) }))
            if (series.isNotEmpty()) rows.add(HomeRow("Popular Series", series.map { RowCard(it) }))

            val customCatalogs = TankStorage.getAddons(this@MainActivity)
                .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA }
                .flatMap { addon -> addon.catalogs.map { addon to it } }
                .take(2)

            customCatalogs.forEach { (addon, cat) ->
                val items = AddonEngine.fetchCatalog(cat.type, cat.id, addon.baseUrl).take(18)
                if (items.isNotEmpty()) rows.add(HomeRow("${cat.name} (${addon.name})", items.map { RowCard(it) }))
            }

            rowsAdapter.submit(rows.toList())
            if (rows.isEmpty()) {
                heroDesc.text = "Could not reach catalog. Check Wi-Fi connection."
            } else {
                val first = rows.first().items.first().meta
                heroTitle.text = first.name
                heroDesc.text = first.description.ifBlank { "Press OK to view details and load streams." }
            }
        }
    }

    // =========================================================================
    // MOVIES / SERIES: Genre Filter Bar + 5-Column Poster Grid
    // =========================================================================

    private fun renderBrowseGrid(type: String) {
        contentHost.removeAllViews()
        val genres = listOf(
            "Popular", "Action", "Animation", "Sci-Fi", "Comedy",
            "Drama", "Thriller", "Horror", "Documentary"
        )
        var selectedGenre = "Popular"

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        val header = TextView(this).apply {
            text = if (type == "movie") "Movies" else "Series"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        }

        val genreBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 10) }
        }

        val statusTv = TextView(this).apply {
            text = "Loading..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 6))
        }

        val gridAdapter = PosterGridAdapter { openDetail(it) }
        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 5)
            adapter = gridAdapter
            setHasFixedSize(true)
            setItemViewCacheSize(15)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val genreButtons = mutableListOf<Pair<String, Button>>()

        fun fetchGenre(genre: String) {
            selectedGenre = genre
            genreButtons.forEach { (g, b) ->
                val isSel = g == selectedGenre
                b.setTextColor(if (isSel) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
                b.background = UiHelpers.focusableBg(
                    this,
                    normalColor = if (isSel) ThemeColors.ACCENT_DIM else ThemeColors.BG_SURFACE
                )
            }
            statusTv.text = "Loading $genre ${if (type == "movie") "movies" else "series"}..."
            loadJob?.cancel()
            loadJob = scope.launch {
                val items = AddonEngine.fetchCatalog(type = type, genre = genre)
                gridAdapter.submit(items)
                statusTv.text = if (items.isEmpty()) "No titles found for $genre." else "${items.size} titles"
            }
        }

        genres.forEach { g ->
            val btn = Button(this).apply {
                text = g
                isAllCaps = false
                textSize = 11.5f
                isFocusable = true
                val h = UiHelpers.dp(context, 10)
                val v = UiHelpers.dp(context, 5)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(context, 6) }
                setOnClickListener { fetchGenre(g) }
            }
            genreButtons.add(g to btn)
            genreBar.addView(btn)
        }

        container.addView(header)
        container.addView(genreBar)
        container.addView(statusTv)
        container.addView(grid)
        contentHost.addView(container)

        fetchGenre("Popular")
    }

    // =========================================================================
    // LIVE TV: M3U Playlist Browser & Direct ExoPlayer Playback
    // =========================================================================

    private fun renderLiveTv() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }
        val title = TextView(this).apply {
            text = "Live TV (IPTV)"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val setupBtn = Button(this).apply {
            text = "Configure M3U (QR)"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            setOnClickListener { switchSection(Section.ADDONS) }
        }
        headerRow.addView(title)
        headerRow.addView(setupBtn)
        container.addView(headerRow)

        val m3uUrl = TankStorage.getM3uUrl(this)
        if (m3uUrl.isBlank()) {
            container.addView(TextView(this).apply {
                text = "No M3U playlist configured yet.\n\nGo to Account & Addons, scan the QR code on your phone, and paste your M3U / M3U8 playlist URL under Live TV."
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 14f
                setPadding(0, UiHelpers.dp(context, 18), 0, 0)
            })
            contentHost.addView(container)
            return
        }

        val groupBtn = Button(this).apply {
            text = "Group: All Channels ▾"
            isAllCaps = false
            setTextColor(ThemeColors.ACCENT)
            textSize = 12.5f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }
        val statusTv = TextView(this).apply {
            text = "Loading M3U channels..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 6))
        }

        val chAdapter = LiveChannelAdapter { ch ->
            val singleStream = listOf(StreamItem("Live TV", ch.name, ch.url, null, emptyMap(), resolution = "LIVE"))
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra("contentId", "livetv_${ch.name.hashCode()}")
                    .putExtra("type", "live")
                    .putExtra("contentName", ch.name)
                    .putExtra("displayTitle", "LIVE  •  ${ch.name}")
                    .putExtra("isLiveTv", true)
                    .putExtra("streamIndex", 0)
                    .putExtra("streamsJson", AddonEngine.serializeStreams(singleStream))
            )
        }
        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = chAdapter
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        container.addView(groupBtn)
        container.addView(statusTv)
        container.addView(recycler)
        contentHost.addView(container)

        loadJob = scope.launch {
            val all = LiveTvEngine.loadChannels(this@MainActivity)
            if (all.isEmpty()) {
                statusTv.text = "Could not load channels from M3U URL. Check the link in Account & Addons."
                return@launch
            }
            val groups = listOf("All Channels") + all.map { it.group }.distinct().sorted()
            var activeGroup = "All Channels"

            fun applyGroup(g: String) {
                activeGroup = g
                groupBtn.text = "Group: $g ▾"
                val filtered = if (g == "All Channels") all else all.filter { it.group == g }
                chAdapter.submit(filtered)
                statusTv.text = "${filtered.size} channels"
            }

            groupBtn.setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Select Channel Group")
                    .setItems(groups.toTypedArray()) { _, which -> applyGroup(groups[which]) }
                    .show()
            }
            applyGroup(activeGroup)
        }
    }

    // =========================================================================
    // CALENDAR: Upcoming & Recently Aired Episodes from Your Shows
    // =========================================================================

    private data class CalendarEntry(
        val show: MetaItem,
        val episode: EpisodeItem,
        val airTimeMs: Long,
        val dateLabel: String
    )

    private fun renderCalendar() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        container.addView(TextView(this).apply {
            text = "Release Calendar"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 4))
        })

        val statusTv = TextView(this).apply {
            text = "Checking upcoming episodes for your Library & Continue Watching shows..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        }
        container.addView(statusTv)

        val calAdapter = CalendarAdapter { entry -> openDetail(entry.show) }
        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = calAdapter
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        container.addView(recycler)
        contentHost.addView(container)

        loadJob = scope.launch {
            val seriesIds = (TankStorage.getLibrary(this@MainActivity).filter { it.type == "series" }.map { it.id } +
                TankStorage.getContinueWatching(this@MainActivity).filter { it.type == "series" }.map { it.contentId })
                .distinct()
                .take(15)

            if (seriesIds.isEmpty()) {
                statusTv.text = "Add TV series or anime to your Library (or start watching them) to populate your Release Calendar."
                return@launch
            }

            val isoFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val outFmt = SimpleDateFormat("EEE, dd MMM", Locale.UK)
            val now = System.currentTimeMillis()
            val windowStart = now - (14L * 86_400_000L)
            val windowEnd = now + (45L * 86_400_000L)

            val details = seriesIds.map { sid -> async { AddonEngine.fetchMeta("series", sid) } }.awaitAll().filterNotNull()
            val entries = mutableListOf<CalendarEntry>()
            details.forEach { d ->
                d.episodes.forEach { ep ->
                    val rawDate = ep.released.take(10)
                    if (rawDate.length == 10) {
                        val parsedMs = runCatching { isoFmt.parse(rawDate)?.time }.getOrNull()
                        if (parsedMs != null && parsedMs in windowStart..windowEnd) {
                            val tag = if (parsedMs >= now - 86_400_000L) "UPCOMING" else "RECENT"
                            entries.add(CalendarEntry(d.meta, ep, parsedMs, "$tag  •  ${outFmt.format(parsedMs)}"))
                        }
                    }
                }
            }

            val sorted = entries.sortedBy { it.airTimeMs }
            calAdapter.submit(sorted)
            statusTv.text = if (sorted.isEmpty()) {
                "No upcoming or recent episodes (within -14 / +45 days) for your ${seriesIds.size} tracked shows."
            } else {
                "${sorted.size} episodes across your tracked series"
            }
        }
    }

    // =========================================================================
    // YOUTUBE: SmartTube / YouTube One-Click Hub
    // =========================================================================

    private fun renderYouTube() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 22)
            setPadding(pad, UiHelpers.dp(context, 18), pad, pad)
        }

        container.addView(TextView(this).apply {
            text = "YouTube Hub"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        })

        val candidates = listOf(
            "SmartTube (Stable)" to "com.teamsmart.videomanager.tv",
            "SmartTube (Beta)" to "com.liskovsoft.smarttubetv.beta",
            "YouTube for Fire TV" to "com.amazon.firetv.youtube",
            "YouTube Android TV" to "com.google.android.youtube.tv"
        )

        val installed = candidates.mapNotNull { (label, pkg) ->
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) Triple(label, pkg, launch) else null
        }

        if (installed.isNotEmpty()) {
            container.addView(TextView(this).apply {
                text = "Launch your ad-free YouTube client directly from Nuvio Tank:"
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 13f
                setPadding(0, 0, 0, UiHelpers.dp(context, 14))
            })
            installed.forEach { (label, pkg, launchIntent) ->
                val btn = Button(this).apply {
                    text = "▶  Launch $label"
                    isAllCaps = false
                    setTextColor(ThemeColors.TEXT_PRIMARY)
                    textSize = 14f
                    background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
                    val h = UiHelpers.dp(context, 18)
                    val v = UiHelpers.dp(context, 12)
                    setPadding(h, v, h, v)
                    layoutParams = LinearLayout.LayoutParams(
                        UiHelpers.dp(context, 340), ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = UiHelpers.dp(context, 10) }
                    setOnClickListener {
                        runCatching { startActivity(launchIntent) }
                            .onFailure { Toast.makeText(this@MainActivity, "Failed to launch $pkg", Toast.LENGTH_SHORT).show() }
                    }
                }
                container.addView(btn)
            }
        } else {
            container.addView(TextView(this).apply {
                text = "SmartTube is not installed on this Fire TV Stick yet.\n\nSmartTube supports Fire OS 5 (Android 5.1), includes ad-blocking + SponsorBlock, and runs smoothly on 1 GB RAM. Sideload the latest SmartTube APK via atvTools (same pm install method) and it will appear right here as a 1-click button."
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 13.5f
                setPadding(0, UiHelpers.dp(context, 8), 0, UiHelpers.dp(context, 16))
            })
            val qrRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val qr = ImageView(this).apply {
                val sz = UiHelpers.dp(context, 140)
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply { rightMargin = UiHelpers.dp(context, 16) }
                setBackgroundColor(Color.WHITE)
                setImageBitmap(UiHelpers.generateQrBitmap("https://github.com/yuliskov/SmartTube/releases", 300))
            }
            val qrText = TextView(this).apply {
                text = "Scan to grab SmartTube APK\ngithub.com/yuliskov/SmartTube/releases"
                setTextColor(ThemeColors.ACCENT)
                textSize = 13f
            }
            qrRow.addView(qr)
            qrRow.addView(qrText)
            container.addView(qrRow)
        }

        contentHost.addView(container)
    }

    // =========================================================================
    // SEARCH & LIBRARY
    // =========================================================================

    private fun renderSearch() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        container.addView(TextView(this).apply {
            text = "Search Movies & Series"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 12) }
        }

        val input = EditText(this).apply {
            hint = "Type title (e.g. Demon Slayer, Dune, Severance)..."
            setHintTextColor(ThemeColors.TEXT_SECONDARY)
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 14f
            setSingleLine(true)
            background = UiHelpers.focusableBg(context)
            val p = UiHelpers.dp(context, 10)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = UiHelpers.dp(context, 10) }
        }

        val statusTv = TextView(this).apply {
            text = "Enter a title and press Search."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        }

        val gridAdapter = PosterGridAdapter { openDetail(it) }
        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 5)
            adapter = gridAdapter
            setItemViewCacheSize(15)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        fun runSearch() {
            val q = input.text.toString().trim()
            if (q.isEmpty()) return
            statusTv.text = "Searching \"$q\"..."
            loadJob?.cancel()
            loadJob = scope.launch {
                val mDef = async { AddonEngine.fetchCatalog("movie", searchQuery = q) }
                val sDef = async { AddonEngine.fetchCatalog("series", searchQuery = q) }
                val combined = (mDef.await().take(20) + sDef.await().take(20))
                gridAdapter.submit(combined)
                statusTv.text = if (combined.isEmpty()) "No matches for \"$q\"." else "${combined.size} results"
                if (combined.isNotEmpty()) grid.requestFocus()
            }
        }

        val goBtn = Button(this).apply {
            text = "Search"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 18)
            val v = UiHelpers.dp(context, 10)
            setPadding(h, v, h, v)
            setOnClickListener { runSearch() }
        }

        searchRow.addView(input)
        searchRow.addView(goBtn)
        container.addView(searchRow)
        container.addView(statusTv)
        container.addView(grid)
        contentHost.addView(container)
    }

    private fun renderLibrary() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        val lib = TankStorage.getLibrary(this)
        container.addView(TextView(this).apply {
            text = "My Library (${lib.size})"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        })

        if (lib.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "Your library is empty.\nSign into your Nuvio account under Account & Addons to sync your saved items, or add titles directly from any details page."
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 14f
                setPadding(0, UiHelpers.dp(context, 24), 0, 0)
            })
        } else {
            val gridAdapter = PosterGridAdapter { openDetail(it) }
            gridAdapter.submit(lib.map { MetaItem(it.id, it.type, it.name, it.poster, releaseInfo = it.releaseInfo) })
            val grid = RecyclerView(this).apply {
                layoutManager = GridLayoutManager(this@MainActivity, 5)
                adapter = gridAdapter
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            container.addView(grid)
        }
        contentHost.addView(container)
    }

    // =========================================================================
    // ACCOUNT & ADDONS: QR Companion Sign-In, Sync, Profile Switcher & Addons
    // =========================================================================

    private fun renderAddons() {
        contentHost.removeAllViews()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, pad)
        }

        val url = "http://$serverIp:8765"

        val leftCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiHelpers.roundedBg(
                context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 12
            )
            val p = UiHelpers.dp(context, 14)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(context, 245),
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { rightMargin = UiHelpers.dp(context, 16) }
        }

        leftCard.addView(TextView(this).apply {
            text = "Scan to Sign In & Setup"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        })
        leftCard.addView(TextView(this).apply {
            text = "Sign in to Nuvio Cloud, paste Addon URLs, or add an IPTV M3U playlist from your phone"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 4), 0, UiHelpers.dp(context, 10))
        })

        leftCard.addView(ImageView(this).apply {
            val sz = UiHelpers.dp(context, 155)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setBackgroundColor(Color.WHITE)
            setImageBitmap(UiHelpers.generateQrBitmap(url, 360))
        })

        leftCard.addView(TextView(this).apply {
            text = url
            setTextColor(ThemeColors.ACCENT)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 8), 0, UiHelpers.dp(context, 2))
        })
        leftCard.addView(TextView(this).apply {
            text = serverStatus
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 10.5f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })

        leftCard.addView(Button(this).apply {
            text = "+ Add Manifest Manually"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 7)
            setPadding(h, v, h, v)
            setOnClickListener { showManualAddonDialog() }
        })

        // Right Column: Nuvio Account Status + Installed Addons
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        val account = TankStorage.getAccountSession(this)
        val accBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiHelpers.roundedBg(
                context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 8
            )
            val p = UiHelpers.dp(context, 12)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 12) }
        }

        val accInfo = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        if (account == null) {
            accInfo.addView(TextView(this).apply {
                text = "Nuvio Cloud: Not signed in"
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            })
            accInfo.addView(TextView(this).apply {
                text = "Scan the QR code on the left to log in and pull your addons & library."
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 11.5f
            })
            accBox.addView(accInfo)
        } else {
            val activeName = account.profiles.firstOrNull { it.profileIndex == account.activeProfileIndex }?.name ?: "Main"
            accInfo.addView(TextView(this).apply {
                text = "Nuvio Cloud: ${account.email}"
                setTextColor(ThemeColors.ACCENT)
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
            })
            accInfo.addView(TextView(this).apply {
                text = "Active Profile: $activeName"
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 11.5f
            })
            accBox.addView(accInfo)

            accBox.addView(Button(this).apply {
                text = "Sync Now"
                isAllCaps = false
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 11.5f
                background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
                val h = UiHelpers.dp(context, 12)
                val v = UiHelpers.dp(context, 6)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(context, 6) }
                setOnClickListener {
                    Toast.makeText(this@MainActivity, "Syncing Nuvio Cloud...", Toast.LENGTH_SHORT).show()
                    scope.launch {
                        val res = NuvioCloudSync.syncAll(this@MainActivity)
                        Toast.makeText(this@MainActivity, res.summary, Toast.LENGTH_LONG).show()
                        renderAddons()
                    }
                }
            })

            if (account.profiles.size > 1) {
                accBox.addView(Button(this).apply {
                    text = "Profile"
                    isAllCaps = false
                    setTextColor(ThemeColors.TEXT_PRIMARY)
                    textSize = 11.5f
                    background = UiHelpers.focusableBg(context)
                    val h = UiHelpers.dp(context, 10)
                    val v = UiHelpers.dp(context, 6)
                    setPadding(h, v, h, v)
                    setOnClickListener {
                        val names = account.profiles.map { it.name }.toTypedArray()
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Switch Nuvio Profile")
                            .setItems(names) { _, which ->
                                val chosen = account.profiles[which]
                                TankStorage.saveAccountSession(
                                    this@MainActivity,
                                    account.copy(activeProfileIndex = chosen.profileIndex)
                                )
                                scope.launch {
                                    val res = NuvioCloudSync.syncAll(this@MainActivity)
                                    Toast.makeText(this@MainActivity, res.summary, Toast.LENGTH_LONG).show()
                                    renderAddons()
                                }
                            }
                            .show()
                    }
                })
            }
        }
        rightCol.addView(accBox)

        val addons = TankStorage.getAddons(this)
        rightCol.addView(TextView(this).apply {
            text = "Installed Addons (${addons.size})"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        })

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        addons.forEach { addon ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.roundedBg(
                    context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 8
                )
                val p = UiHelpers.dp(context, 10)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(context, 7) }
            }

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { rightMargin = UiHelpers.dp(context, 10) }
            }
            info.addView(TextView(this).apply {
                text = addon.name
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
            })
            val caps = buildList {
                if (addon.hasStreams) add("Streams")
                if (addon.hasSubtitles) add("Subtitles")
                if (addon.catalogs.isNotEmpty()) add("${addon.catalogs.size} Catalogs")
            }.joinToString(" • ").ifBlank { "Catalog / Metadata" }
            info.addView(TextView(this).apply {
                text = caps
                setTextColor(ThemeColors.ACCENT)
                textSize = 11f
            })
            info.addView(TextView(this).apply {
                text = addon.manifestUrl
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            row.addView(info)

            if (addon.manifestUrl != TankStorage.DEFAULT_CINEMETA) {
                row.addView(Button(this).apply {
                    text = "Remove"
                    isAllCaps = false
                    setTextColor(Color.WHITE)
                    textSize = 11.5f
                    background = UiHelpers.focusableBg(context, normalColor = ThemeColors.DANGER)
                    val h = UiHelpers.dp(context, 12)
                    val v = UiHelpers.dp(context, 6)
                    setPadding(h, v, h, v)
                    setOnClickListener {
                        TankStorage.removeAddon(this@MainActivity, addon.manifestUrl)
                        renderAddons()
                    }
                })
            }
            listBox.addView(row)
        }

        scroll.addView(listBox)
        rightCol.addView(scroll)
        root.addView(leftCard)
        root.addView(rightCol)
        contentHost.addView(root)
    }

    // =========================================================================
    // SETTINGS: Fixed Overlap Bug + Direct Pickers + Focus Preservation
    // =========================================================================

    private fun renderSettings(focusRowIndex: Int = -1) {
        contentHost.removeAllViews() // Fixes v0.2 stacking/distortion bug!

        val scroll = ScrollView(this).apply {
            val pad = UiHelpers.dp(context, 20)
            setPadding(pad, UiHelpers.dp(context, 14), pad, pad)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        col.addView(TextView(this).apply {
            text = "Settings"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })

        val s = TankStorage.getSettings(this)
        val rowViews = mutableListOf<View>()

        fun addSettingRow(title: String, subtitle: String, value: String, onClick: (Int) -> Unit) {
            val idx = rowViews.size
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.focusableBg(context)
                isFocusable = true
                val p = UiHelpers.dp(context, 11)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(context, 7) }
                setOnClickListener { onClick(idx) }
            }
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { rightMargin = UiHelpers.dp(context, 12) }
            }
            left.addView(TextView(this).apply {
                text = title
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
            })
            left.addView(TextView(this).apply {
                text = subtitle
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 11f
            })
            row.addView(left)
            row.addView(TextView(this).apply {
                text = value
                setTextColor(ThemeColors.ACCENT)
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
            })
            rowViews.add(row)
            col.addView(row)
        }

        val audioLangs = listOf(
            "en" to "English",
            "ja" to "Japanese (Anime)",
            "es" to "Spanish",
            "fr" to "French",
            "hi" to "Hindi",
            "de" to "German",
            "auto" to "Stream Default"
        )
        addSettingRow(
            "Primary Audio Language",
            "Automatically selects your preferred language instead of Russian/Polish tracks",
            audioLangs.firstOrNull { it.first == s.preferredAudioLang }?.second ?: "English"
        ) { idx ->
            AlertDialog.Builder(this)
                .setTitle("Select Primary Audio Language")
                .setItems(audioLangs.map { it.second }.toTypedArray()) { _, which ->
                    TankStorage.updateSettings(this) { it.copy(preferredAudioLang = audioLangs[which].first) }
                    renderSettings(idx)
                }
                .show()
        }

        addSettingRow(
            "Skip Audio Description (AD) Tracks",
            "Avoids narrated descriptive audio and commentary tracks automatically",
            if (s.skipAudioDescription) "ON" else "OFF"
        ) { idx ->
            TankStorage.updateSettings(this) { it.copy(skipAudioDescription = !it.skipAudioDescription) }
            renderSettings(idx)
        }

        val subLangs = listOf("en" to "English", "off" to "Off by Default", "es" to "Spanish", "fr" to "French", "auto" to "Stream Default")
        addSettingRow(
            "Preferred Subtitle Language",
            "Default embedded subtitle language when playback starts",
            subLangs.firstOrNull { it.first == s.preferredSubLang }?.second ?: "English"
        ) { idx ->
            AlertDialog.Builder(this)
                .setTitle("Select Preferred Subtitle Language")
                .setItems(subLangs.map { it.second }.toTypedArray()) { _, which ->
                    TankStorage.updateSettings(this) { it.copy(preferredSubLang = subLangs[which].first) }
                    renderSettings(idx)
                }
                .show()
        }

        val subSizes = listOf(14f, 16f, 18f, 20f, 22f, 24f, 28f)
        addSettingRow(
            "Subtitle Font Size",
            "Pick an exact font size directly (no cycling)",
            "${s.subtitleSizeSp.toInt()}sp"
        ) { idx ->
            AlertDialog.Builder(this)
                .setTitle("Select Subtitle Size")
                .setItems(subSizes.map { "${it.toInt()}sp" }.toTypedArray()) { _, which ->
                    TankStorage.updateSettings(this) { it.copy(subtitleSizeSp = subSizes[which]) }
                    renderSettings(idx)
                }
                .show()
        }

        val edgeNames = arrayOf("Crisp Outline (No Box)", "Drop Shadow (No Box)", "Subtle Translucent Box")
        addSettingRow(
            "Subtitle Style",
            "Choose edge rendering for clean subtitles",
            edgeNames.getOrElse(s.subtitleEdgeStyle) { edgeNames[0] }
        ) { idx ->
            AlertDialog.Builder(this)
                .setTitle("Select Subtitle Style")
                .setItems(edgeNames) { _, which ->
                    TankStorage.updateSettings(this) { it.copy(subtitleEdgeStyle = which) }
                    renderSettings(idx)
                }
                .show()
        }

        addSettingRow(
            "Subtitle Color",
            "White or Cinema Yellow captions",
            if (s.subtitleYellow) "Cinema Yellow" else "Crisp White"
        ) { idx ->
            val opts = arrayOf("Crisp White", "Cinema Yellow")
            AlertDialog.Builder(this)
                .setTitle("Select Subtitle Color")
                .setItems(opts) { _, which ->
                    TankStorage.updateSettings(this) { it.copy(subtitleYellow = (which == 1)) }
                    renderSettings(idx)
                }
                .show()
        }

        addSettingRow(
            "Default App Volume",
            "Software volume (0-100% ExoPlayer attenuation, 105-200% Loudness Boost)",
            "${s.appVolumePercent}%"
        ) { idx ->
            val vols = listOf(30, 50, 70, 85, 100, 120, 150, 180)
            AlertDialog.Builder(this)
                .setTitle("Set Default Volume")
                .setItems(vols.map { "$it%" }.toTypedArray()) { _, which ->
                    TankStorage.updateSettings(this) { it.copy(appVolumePercent = vols[which]) }
                    renderSettings(idx)
                }
                .show()
        }

        addSettingRow(
            "Night / Dialogue Mode (EQ)",
            "Cuts heavy bass rumble (-7 dB) and boosts speech clarity (+4.5 dB)",
            if (s.nightMode) "ON" else "OFF"
        ) { idx ->
            TankStorage.updateSettings(this) { it.copy(nightMode = !it.nightMode) }
            renderSettings(idx)
        }

        addSettingRow(
            "Hardware-Aware Stream Sorting",
            "Ranks 1080p/720p H.264 streams above 4K/10-bit HEVC",
            if (s.hardwareAwareSort) "ON" else "OFF"
        ) { idx ->
            TankStorage.updateSettings(this) { it.copy(hardwareAwareSort = !it.hardwareAwareSort) }
            renderSettings(idx)
        }

        addSettingRow(
            "Auto-Failover on Decode Error",
            "Automatically tries the next stream if hardware decoding fails",
            if (s.autoFailover) "ON" else "OFF"
        ) { idx ->
            TankStorage.updateSettings(this) { it.copy(autoFailover = !it.autoFailover) }
            renderSettings(idx)
        }

        addSettingRow(
            "Clear Poster Image Cache",
            "Frees RAM if the stick feels sluggish",
            "Run"
        ) { idx ->
            Coil.imageLoader(this).memoryCache?.clear()
            Toast.makeText(this, "Image cache cleared", Toast.LENGTH_SHORT).show()
            renderSettings(idx)
        }

        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val availMb = mi.availMem / (1024 * 1024)
        val totalMb = mi.totalMem / (1024 * 1024)

        col.addView(TextView(this).apply {
            text = "Device: ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • RAM: ${availMb}MB free / ${totalMb}MB total • Nuvio Tank v0.3"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
            setPadding(UiHelpers.dp(context, 4), UiHelpers.dp(context, 10), 0, 0)
        })

        scroll.addView(col)
        contentHost.addView(scroll)

        if (focusRowIndex in rowViews.indices) {
            rowViews[focusRowIndex].post { rowViews[focusRowIndex].requestFocus() }
        }
    }

    // =========================================================================
    // Helpers & Adapters
    // =========================================================================

    private fun openDetail(item: MetaItem) {
        startActivity(
            Intent(this, DetailActivity::class.java)
                .putExtra("type", item.type)
                .putExtra("id", item.id)
                .putExtra("name", item.name)
                .putExtra("poster", item.poster)
        )
    }

    private fun startConfigServer() {
        serverIp = UiHelpers.getLocalIpAddress()
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                PhoneConfigServer(this@MainActivity, 8765) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Synced from phone", Toast.LENGTH_SHORT).show()
                        if (activeSection == Section.ADDONS || activeSection == Section.SETTINGS || activeSection == Section.LIVE_TV) {
                            renderCurrentSection()
                        }
                    }
                }.also { it.start() }
            }
            withContext(Dispatchers.Main) {
                result.onSuccess {
                    server = it
                    serverStatus = "Companion server active"
                }.onFailure { err ->
                    serverStatus = "Server error: ${err.javaClass.simpleName}"
                }
                if (activeSection == Section.ADDONS) renderAddons()
            }
        }
    }

    private fun installAddonUrl(rawUrl: String) {
        val clean = rawUrl.trim()
            .replaceFirst(Regex("^stremio://", RegexOption.IGNORE_CASE), "https://")
        if (!clean.startsWith("http")) {
            Toast.makeText(this, "URL must start with https:// or stremio://", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Installing addon...", Toast.LENGTH_SHORT).show()
        scope.launch(Dispatchers.IO) {
            val added = TankStorage.addAddon(this@MainActivity, clean)
            withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, "Installed: ${added.name}", Toast.LENGTH_LONG).show()
                if (activeSection == Section.ADDONS) renderAddons()
            }
        }
    }

    private fun showManualAddonDialog() {
        val input = EditText(this).apply {
            hint = "https://.../manifest.json"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Install Addon Manifest")
            .setView(input)
            .setPositiveButton("Install") { _, _ -> installAddonUrl(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(adbAddonReceiver) }
        server?.stop()
        scope.cancel()
    }

    private class HomeRowsAdapter(
        private val onFocus: (RowCard) -> Unit,
        private val onClick: (RowCard) -> Unit
    ) : RecyclerView.Adapter<HomeRowsAdapter.RowVH>() {

        private var rows: List<HomeRow> = emptyList()
        fun submit(newRows: List<HomeRow>) { rows = newRows; notifyDataSetChanged() }

        class RowVH(val root: LinearLayout, val title: TextView, val rv: RecyclerView) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val ctx = parent.context
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 14) }
            }
            val tv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(UiHelpers.dp(ctx, 4), 0, 0, UiHelpers.dp(ctx, 6))
            }
            val rv = RecyclerView(ctx).apply {
                layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
                isNestedScrollingEnabled = false
                setItemViewCacheSize(8)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            box.addView(tv)
            box.addView(rv)
            return RowVH(box, tv, rv)
        }

        override fun getItemCount(): Int = rows.size
        override fun onBindViewHolder(holder: RowVH, position: Int) {
            val row = rows[position]
            holder.title.text = row.title
            holder.rv.adapter = HorizontalCardAdapter(row.items, onFocus, onClick)
        }
    }

    private class HorizontalCardAdapter(
        private val items: List<RowCard>,
        private val onFocus: (RowCard) -> Unit,
        private val onClick: (RowCard) -> Unit
    ) : RecyclerView.Adapter<HorizontalCardAdapter.CardVH>() {

        class CardVH(val card: LinearLayout, val img: ImageView, val title: TextView, val progTrack: FrameLayout, val progFill: View) :
            RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 5)
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(UiHelpers.dp(ctx, 122), ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { rightMargin = UiHelpers.dp(ctx, 10) }
            }
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#141724"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, UiHelpers.dp(ctx, 162))
            }
            val progTrack = FrameLayout(ctx).apply {
                setBackgroundColor(Color.parseColor("#2A2F42"))
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, UiHelpers.dp(ctx, 4))
                    .apply { topMargin = UiHelpers.dp(ctx, 4) }
            }
            val progFill = View(ctx).apply {
                setBackgroundColor(ThemeColors.ACCENT)
                layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            progTrack.addView(progFill)
            val title = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(UiHelpers.dp(ctx, 2), UiHelpers.dp(ctx, 5), UiHelpers.dp(ctx, 2), 0)
            }
            card.addView(img); card.addView(progTrack); card.addView(title)
            return CardVH(card, img, title, progTrack, progFill)
        }

        override fun getItemCount(): Int = items.size
        override fun onBindViewHolder(holder: CardVH, position: Int) {
            val item = items[position]
            holder.title.text = item.meta.name
            holder.img.load(item.meta.poster) { size(220, 330); crossfade(false) }
            val prog = item.progress
            if (prog != null && prog.progressPercent > 0) {
                holder.progTrack.visibility = View.VISIBLE
                val fullW = UiHelpers.dp(holder.card.context, 112)
                holder.progFill.layoutParams = FrameLayout.LayoutParams(
                    (fullW * prog.progressPercent / 100).coerceAtLeast(UiHelpers.dp(holder.card.context, 6)),
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            } else {
                holder.progTrack.visibility = View.GONE
            }
            holder.card.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) onFocus(item) }
            holder.card.setOnClickListener { onClick(item) }
        }
    }

    private class PosterGridAdapter(
        private val onClick: (MetaItem) -> Unit
    ) : RecyclerView.Adapter<PosterGridAdapter.VH>() {

        private var items: List<MetaItem> = emptyList()
        fun submit(newItems: List<MetaItem>) { items = newItems; notifyDataSetChanged() }

        class VH(val card: LinearLayout, val img: ImageView, val title: TextView) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val pad = UiHelpers.dp(ctx, 5)
                setPadding(pad, pad, pad, pad)
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { val m = UiHelpers.dp(ctx, 5); setMargins(m, m, m, m) }
            }
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#141724"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, UiHelpers.dp(ctx, 168))
            }
            val title = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 11.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(UiHelpers.dp(ctx, 2), UiHelpers.dp(ctx, 5), UiHelpers.dp(ctx, 2), 0)
            }
            card.addView(img); card.addView(title)
            return VH(card, img, title)
        }

        override fun getItemCount(): Int = items.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.name
            holder.img.load(item.poster) { size(220, 330); crossfade(false) }
            holder.card.setOnClickListener { onClick(item) }
        }
    }

    private class LiveChannelAdapter(
        private val onClick: (LiveChannel) -> Unit
    ) : RecyclerView.Adapter<LiveChannelAdapter.VH>() {

        private var items: List<LiveChannel> = emptyList()
        fun submit(newItems: List<LiveChannel>) { items = newItems; notifyDataSetChanged() }

        class VH(val row: LinearLayout, val title: TextView, val group: TextView) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 11)
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiHelpers.dp(ctx, 6) }
            }
            val title = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val group = TextView(ctx).apply {
                setTextColor(ThemeColors.ACCENT)
                textSize = 11.5f
            }
            row.addView(title); row.addView(group)
            return VH(row, title, group)
        }

        override fun getItemCount(): Int = items.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = items[position]
            holder.title.text = ch.name
            holder.group.text = ch.group
            holder.row.setOnClickListener { onClick(ch) }
        }
    }

    private class CalendarAdapter(
        private val onClick: (CalendarEntry) -> Unit
    ) : RecyclerView.Adapter<CalendarAdapter.VH>() {

        private var items: List<CalendarEntry> = emptyList()
        fun submit(newItems: List<CalendarEntry>) { items = newItems; notifyDataSetChanged() }

        class VH(val row: LinearLayout, val showTv: TextView, val epTv: TextView, val dateTv: TextView) :
            RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 11)
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiHelpers.dp(ctx, 6) }
            }
            val left = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val showTv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
            }
            val epTv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 12f
            }
            left.addView(showTv); left.addView(epTv)
            val dateTv = TextView(ctx).apply {
                setTextColor(ThemeColors.ACCENT)
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
            }
            row.addView(left); row.addView(dateTv)
            return VH(row, showTv, epTv, dateTv)
        }

        override fun getItemCount(): Int = items.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.showTv.text = item.show.name
            holder.epTv.text = "S${item.episode.season}E${item.episode.episode} • ${item.episode.title}"
            holder.dateTv.text = item.dateLabel
            holder.row.setOnClickListener { onClick(item) }
        }
    }
}
