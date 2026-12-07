package com.nuvio.tank

import android.app.ActivityManager
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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

    // Non-destructive Home refresh tracking (prevents cold-start double-fetch & focus wipe on Back)
    private var hasCompletedInitialResume = false
    private var homeRowsAdapter: HomeRowsAdapter? = null
    private var cachedHomeCatalogRows: List<HomeRow> = emptyList()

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
            text = "TANK v0.4"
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
        if (!hasCompletedInitialResume) {
            hasCompletedInitialResume = true
            return
        }
        // Refresh local rows without tearing down scroll/focus or re-fetching network catalogs
        when (activeSection) {
            Section.HOME -> refreshHomeLocalRowsInPlace()
            Section.LIBRARY -> renderLibrary()
            else -> Unit
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val delta = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 5 else -5
            val updated = TankStorage.updateSettings(this) {
                it.copy(appVolumePercent = (it.appVolumePercent + delta).coerceIn(0, 200))
            }
            Toast.makeText(this, "Default App Volume: ${updated.appVolumePercent}%", Toast.LENGTH_SHORT).show()
            return true
        }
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

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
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
        homeRowsAdapter = null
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

    private fun buildLocalHomeRows(): List<HomeRow> {
        val local = mutableListOf<HomeRow>()
        val cw = TankStorage.getContinueWatching(this).filterNot { it.isCompleted }
        if (cw.isNotEmpty()) {
            local.add(
                HomeRow(
                    "Continue Watching",
                    cw.map { w -> RowCard(MetaItem(w.contentId, w.type, w.name, w.poster), w) }
                )
            )
        }
        val lib = TankStorage.getLibrary(this)
        if (lib.isNotEmpty()) {
            local.add(
                HomeRow(
                    "My Library",
                    lib.map { l -> RowCard(MetaItem(l.id, l.type, l.name, l.poster, releaseInfo = l.releaseInfo)) }
                )
            )
        }
        return local
    }

    private fun refreshHomeLocalRowsInPlace() {
        val adapter = homeRowsAdapter ?: return
        adapter.submit(buildLocalHomeRows() + cachedHomeCatalogRows)
    }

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
        homeRowsAdapter = rowsAdapter
        rowsRecycler.adapter = rowsAdapter

        container.addView(heroBox)
        container.addView(rowsRecycler)
        contentHost.addView(container)

        val localNow = buildLocalHomeRows()
        if (localNow.isNotEmpty() || cachedHomeCatalogRows.isNotEmpty()) {
            rowsAdapter.submit(localNow + cachedHomeCatalogRows)
        }

        loadJob = scope.launch {
            val remoteRows = mutableListOf<HomeRow>()
            val moviesDef = async { AddonEngine.fetchCatalog("movie") }
            val seriesDef = async { AddonEngine.fetchCatalog("series") }
            val movies = moviesDef.await().take(20)
            val series = seriesDef.await().take(20)

            if (movies.isNotEmpty()) remoteRows.add(HomeRow("Popular Movies", movies.map { RowCard(it) }))
            if (series.isNotEmpty()) remoteRows.add(HomeRow("Popular Series", series.map { RowCard(it) }))

            val customCatalogs = TankStorage.getAddons(this@MainActivity)
                .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA }
                .flatMap { addon ->
                    addon.catalogs
                        .filter { it.type == "movie" || it.type == "series" }
                        .map { addon to it }
                }
                .take(2)

            customCatalogs.forEach { (addon, cat) ->
                val items = AddonEngine.fetchCatalog(cat.type, cat.id, addon.baseUrl).take(18)
                if (items.isNotEmpty()) remoteRows.add(HomeRow("${cat.name} (${addon.name})", items.map { RowCard(it) }))
            }

            if (remoteRows.isNotEmpty()) cachedHomeCatalogRows = remoteRows
            val combined = buildLocalHomeRows() + cachedHomeCatalogRows
            rowsAdapter.submit(combined)

            if (combined.isEmpty()) {
                heroDesc.text = "Could not reach catalog. Check Wi-Fi connection."
            } else {
                val first = combined.first().items.first().meta
                heroTitle.text = first.name
                heroDesc.text = first.description.ifBlank { "Press OK to view details and load streams." }
            }
        }
    }

    // =========================================================================
    // MOVIES / SERIES: Horizontally Scrollable Genre Bar + 5-Column Poster Grid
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

        val genreScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 10) }
        }
        val genreBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        genreScroll.addView(genreBar)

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
                val h = UiHelpers.dp(context, 11)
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
        container.addView(genreScroll)
        container.addView(statusTv)
        container.addView(grid)
        contentHost.addView(container)

        fetchGenre("Popular")
    }

    // =========================================================================
    // LIVE TV: OOM-Safe M3U + Stremio TV Addons, Group Picker & Channel Search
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
        val refreshBtn = Button(this).apply {
            text = "Refresh"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
            setOnClickListener {
                LiveTvEngine.clearCache()
                renderLiveTv()
            }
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
        headerRow.addView(refreshBtn)
        headerRow.addView(setupBtn)
        container.addView(headerRow)

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }

        val groupBtn = Button(this).apply {
            text = "Group: All Channels ▾"
            isAllCaps = false
            setTextColor(ThemeColors.ACCENT)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 7)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
        }

        val filterInput = EditText(this).apply {
            hint = "Filter channel name..."
            setHintTextColor(ThemeColors.TEXT_SECONDARY)
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 13f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = UiHelpers.focusableBg(context)
            val p = UiHelpers.dp(context, 8)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = UiHelpers.dp(context, 8) }
        }

        val filterGoBtn = Button(this).apply {
            text = "Filter"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 7)
            setPadding(h, v, h, v)
        }

        filterRow.addView(groupBtn)
        filterRow.addView(filterInput)
        filterRow.addView(filterGoBtn)

        val statusTv = TextView(this).apply {
            text = "Loading Live TV channels..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 6))
        }

        var visibleChannels: List<LiveChannel> = emptyList()

        val chAdapter = LiveChannelAdapter { chIndex ->
            val ch = visibleChannels.getOrNull(chIndex) ?: return@LiveChannelAdapter
            launchLiveChannel(ch, visibleChannels, chIndex)
        }
        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = chAdapter
            setItemViewCacheSize(12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        container.addView(filterRow)
        container.addView(statusTv)
        container.addView(recycler)
        contentHost.addView(container)

        loadJob = scope.launch {
            val result = LiveTvEngine.loadChannels(this@MainActivity)
            val all = result.channels
            if (all.isEmpty()) {
                statusTv.text = result.errorMessage
                    ?: "No M3U playlist or Live TV addon configured yet. Go to Account & Addons and scan the QR code to add your M3U URL."
                return@launch
            }

            val groups = listOf("All Channels") + all.map { it.group }.distinct().sorted()
            var activeGroup = "All Channels"

            fun applyFilters() {
                val q = filterInput.text.toString().trim()
                val byGroup = if (activeGroup == "All Channels") all else all.filter { it.group == activeGroup }
                visibleChannels = if (q.isBlank()) byGroup else byGroup.filter {
                    it.name.contains(q, ignoreCase = true) || it.group.contains(q, ignoreCase = true)
                }
                groupBtn.text = "Group: $activeGroup ▾"
                chAdapter.submit(visibleChannels)
                statusTv.text = "${visibleChannels.size} channels"
            }

            groupBtn.setOnClickListener {
                val curIdx = groups.indexOf(activeGroup).coerceAtLeast(0)
                UiHelpers.showTvPickerDialog(
                    context = this@MainActivity,
                    title = "Select Channel Group",
                    options = groups,
                    selectedIndex = curIdx,
                    restoreFocusTo = groupBtn
                ) { which ->
                    activeGroup = groups[which]
                    applyFilters()
                }
            }

            filterGoBtn.setOnClickListener {
                hideKeyboard(filterInput)
                applyFilters()
                if (visibleChannels.isNotEmpty()) recycler.requestFocus()
            }
            filterInput.setOnEditorActionListener { v, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    hideKeyboard(v)
                    applyFilters()
                    if (visibleChannels.isNotEmpty()) recycler.requestFocus()
                    true
                } else false
            }

            applyFilters()
        }
    }

    private fun launchLiveChannel(ch: LiveChannel, channelList: List<LiveChannel>, index: Int) {
        if (ch.url.startsWith("http", ignoreCase = true)) {
            val singleStream = listOf(StreamItem("Live TV", ch.name, ch.url, null, emptyMap(), resolution = "LIVE"))
            val sessionId = PlaybackSessionStore.put(
                streams = singleStream,
                liveChannels = channelList,
                liveChannelIndex = index
            )
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra("sessionId", sessionId)
                    .putExtra("contentId", "livetv_${ch.name.hashCode()}")
                    .putExtra("type", "live")
                    .putExtra("contentName", ch.name)
                    .putExtra("displayTitle", "LIVE  •  ${ch.name}")
                    .putExtra("isLiveTv", true)
                    .putExtra("streamIndex", 0)
            )
            return
        }

        // Resolve Stremio Live TV addon channel streams
        val chId = ch.addonChannelId ?: return
        val chType = ch.addonType ?: "tv"
        Toast.makeText(this, "Loading ${ch.name}...", Toast.LENGTH_SHORT).show()
        scope.launch {
            val streams = AddonEngine.fetchStreams(this@MainActivity, chType, chId)
                .filter { !it.url.isNullOrBlank() }
            if (streams.isEmpty()) {
                Toast.makeText(this@MainActivity, "No playable live stream returned for ${ch.name}", Toast.LENGTH_LONG).show()
                return@launch
            }
            val sessionId = PlaybackSessionStore.put(
                streams = streams,
                liveChannels = channelList,
                liveChannelIndex = index
            )
            startActivity(
                Intent(this@MainActivity, PlayerActivity::class.java)
                    .putExtra("sessionId", sessionId)
                    .putExtra("contentId", "livetv_$chId")
                    .putExtra("type", "live")
                    .putExtra("contentName", ch.name)
                    .putExtra("displayTitle", "LIVE  •  ${ch.name}")
                    .putExtra("isLiveTv", true)
                    .putExtra("streamIndex", 0)
            )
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
    // YOUTUBE: Built-In Ad-Free YouTube Hub + Fixed SmartTube Launcher
    // =========================================================================

    private fun renderYouTube() {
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

        headerRow.addView(TextView(this).apply {
            text = "YouTube"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        // Auto-detect SmartTube (org.smarttube.* + legacy + Leanback + Intent query)
        val installedClients = SmartTubeHelper.findInstalledClients(this)
        val preferredClient = SmartTubeHelper.findPreferredSmartTube(this)
        if (preferredClient != null) {
            headerRow.addView(Button(this).apply {
                text = "Open ${preferredClient.label}"
                isAllCaps = false
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 12f
                background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
                val h = UiHelpers.dp(context, 12)
                val v = UiHelpers.dp(context, 6)
                setPadding(h, v, h, v)
                setOnClickListener {
                    if (installedClients.size == 1) {
                        runCatching { startActivity(preferredClient.launchIntent) }
                    } else {
                        UiHelpers.showTvPickerDialog(
                            context = this@MainActivity,
                            title = "Launch External YouTube App",
                            options = installedClients.map { "${it.label} (${it.packageName})" },
                            selectedIndex = 0,
                            restoreFocusTo = this
                        ) { idx ->
                            runCatching { startActivity(installedClients[idx].launchIntent) }
                        }
                    }
                }
            })
        }
        container.addView(headerRow)

        // Search Bar
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }

        val searchInput = EditText(this).apply {
            hint = "Search YouTube videos..."
            setHintTextColor(ThemeColors.TEXT_SECONDARY)
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 13.5f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = UiHelpers.focusableBg(context)
            val p = UiHelpers.dp(context, 9)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = UiHelpers.dp(context, 8) }
        }
        val searchGoBtn = Button(this).apply {
            text = "Search"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12.5f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 14)
            val v = UiHelpers.dp(context, 9)
            setPadding(h, v, h, v)
        }
        searchRow.addView(searchInput)
        searchRow.addView(searchGoBtn)
        container.addView(searchRow)

        // Category Pills
        val categories = listOf(
            "Trending" to "Trending",
            "Trailers" to "official movie trailers 2026",
            "Tech" to "tech reviews",
            "Gaming" to "gaming highlights",
            "Music" to "official music videos",
            "News" to "world news today"
        )
        val catScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }
        val catRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        catScroll.addView(catRow)
        container.addView(catScroll)

        val statusTv = TextView(this).apply {
            text = "Loading YouTube..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 6))
        }
        container.addView(statusTv)

        val ytAdapter = YouTubeGridAdapter { video -> playYouTubeVideo(video) }
        val ytGrid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 3)
            adapter = ytAdapter
            setItemViewCacheSize(12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        container.addView(ytGrid)
        contentHost.addView(container)

        val catButtons = mutableListOf<Pair<String, Button>>()

        fun loadYouTube(label: String, query: String) {
            catButtons.forEach { (catLabel, btn) ->
                val isSel = catLabel == label
                btn.setTextColor(if (isSel) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
                btn.background = UiHelpers.focusableBg(
                    this,
                    normalColor = if (isSel) ThemeColors.ACCENT_DIM else ThemeColors.BG_SURFACE
                )
            }
            statusTv.text = "Loading $label..."
            loadJob?.cancel()
            loadJob = scope.launch {
                val (videos, err) = YouTubeEngine.fetchCategoryOrSearch(query)
                ytAdapter.submit(videos)
                statusTv.text = when {
                    videos.isNotEmpty() -> "${videos.size} videos • Press OK to play ad-free inside Nuvio Tank"
                    !err.isNullOrBlank() -> "YouTube error: $err"
                    else -> "No videos found for \"$query\"."
                }
            }
        }

        categories.forEach { (label, query) ->
            val btn = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 11.5f
                isFocusable = true
                val h = UiHelpers.dp(context, 11)
                val v = UiHelpers.dp(context, 5)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(context, 6) }
                setOnClickListener { loadYouTube(label, query) }
            }
            catButtons.add(label to btn)
            catRow.addView(btn)
        }

        fun submitSearch() {
            val q = searchInput.text.toString().trim()
            if (q.isEmpty()) return
            hideKeyboard(searchInput)
            loadYouTube("\"$q\"", q)
            ytGrid.requestFocus()
        }

        searchGoBtn.setOnClickListener { submitSearch() }
        searchInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                submitSearch()
                true
            } else false
        }

        loadYouTube("Trending", "Trending")
    }

    private fun playYouTubeVideo(video: YouTubeVideoItem) {
        Toast.makeText(this, "Extracting stream for ${video.title.take(36)}...", Toast.LENGTH_SHORT).show()
        scope.launch {
            val resolved = YouTubeEngine.resolvePlayback(this@MainActivity, video.videoId)
            if (resolved.streams.isEmpty()) {
                if (SmartTubeHelper.openVideoInClient(this@MainActivity, video.videoId)) {
                    Toast.makeText(this@MainActivity, "Opening in SmartTube...", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Could not play video: ${resolved.error ?: "unknown error"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return@launch
            }
            val sessionId = PlaybackSessionStore.put(
                streams = resolved.streams,
                externalSubs = resolved.subtitles,
                youtubeVideoId = resolved.videoId
            )
            startActivity(
                Intent(this@MainActivity, PlayerActivity::class.java)
                    .putExtra("sessionId", sessionId)
                    .putExtra("contentId", "yt_${resolved.videoId}")
                    .putExtra("type", "youtube")
                    .putExtra("contentName", resolved.title)
                    .putExtra("displayTitle", resolved.title)
                    .putExtra("isLiveTv", resolved.isLive)
                    .putExtra("streamIndex", 0)
            )
        }
    }

    // =========================================================================
    // SEARCH: Combined Movies + Series Search (Keyboard-Friendly)
    // =========================================================================

    private fun renderSearch() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        val header = TextView(this).apply {
            text = "Search Movies & Series"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        }

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 12) }
        }

        val input = EditText(this).apply {
            hint = "Type title (e.g. Demon Slayer, Dune, Severance)..."
            setHintTextColor(ThemeColors.TEXT_SECONDARY)
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 14f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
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
            hideKeyboard(input)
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

        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                runSearch()
                true
            } else false
        }

        searchRow.addView(input)
        searchRow.addView(goBtn)

        container.addView(header)
        container.addView(searchRow)
        container.addView(statusTv)
        container.addView(grid)
        contentHost.addView(container)
    }

    // =========================================================================
    // LIBRARY: Saved Watchlist
    // =========================================================================

    private fun renderLibrary() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        val lib = TankStorage.getLibrary(this)
        val header = TextView(this).apply {
            text = "My Library (${lib.size})"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        }
        container.addView(header)

        if (lib.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Your library is empty.\nOpen any movie or series and select \"+ Library\" to save it here."
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 14f
                setPadding(0, UiHelpers.dp(context, 24), 0, 0)
            }
            container.addView(empty)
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
    // ACCOUNT & ADDONS: QR Code Phone Setup + Nuvio Cloud Sync + Addon List
    // =========================================================================

    private fun renderAddons() {
        contentHost.removeAllViews()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val pad = UiHelpers.dp(context, 20)
            setPadding(pad, UiHelpers.dp(context, 16), pad, pad)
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
                UiHelpers.dp(context, 255),
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { rightMargin = UiHelpers.dp(context, 18) }
        }

        leftCard.addView(TextView(this).apply {
            text = "Phone QR Setup"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
        })
        leftCard.addView(TextView(this).apply {
            text = "Scan on Wi-Fi to sign into Nuvio, paste AIOStreams/Addons, or add an M3U playlist"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 4), 0, UiHelpers.dp(context, 10))
        })

        leftCard.addView(ImageView(this).apply {
            val sz = UiHelpers.dp(context, 158)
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
            setPadding(0, UiHelpers.dp(context, 8), 0, UiHelpers.dp(context, 3))
        })

        leftCard.addView(TextView(this).apply {
            text = serverStatus
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 10.5f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, UiHelpers.dp(context, 12))
        })

        leftCard.addView(Button(this).apply {
            text = "+ Add Manifest URL"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 14)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            setOnClickListener { showManualAddonDialog(this) }
        })

        // Right Column: Nuvio Cloud Account Card + Installed Addons
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        val account = TankStorage.getAccountSession(this)
        val accCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiHelpers.roundedBg(
                context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 10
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
                .apply { rightMargin = UiHelpers.dp(context, 8) }
        }
        if (account == null) {
            accInfo.addView(TextView(this).apply {
                text = "Nuvio Cloud Sync: Not Signed In"
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
            })
            accInfo.addView(TextView(this).apply {
                text = "Scan the QR code on your phone to sign in and auto-load addons & library."
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 11f
            })
            accCard.addView(accInfo)
        } else {
            val activeProf = account.profiles.firstOrNull { it.profileIndex == account.activeProfileIndex }
            accInfo.addView(TextView(this).apply {
                text = "${account.email}  •  ${activeProf?.name ?: "Main"}"
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
            })
            accInfo.addView(TextView(this).apply {
                text = "Nuvio Cloud Connected"
                setTextColor(ThemeColors.BADGE_GOOD_TEXT)
                textSize = 11f
            })
            accCard.addView(accInfo)

            if (account.profiles.size > 1) {
                accCard.addView(Button(this).apply {
                    text = "Profile"
                    isAllCaps = false
                    setTextColor(ThemeColors.TEXT_PRIMARY)
                    textSize = 11.5f
                    background = UiHelpers.focusableBg(context)
                    val h = UiHelpers.dp(context, 10)
                    val v = UiHelpers.dp(context, 6)
                    setPadding(h, v, h, v)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = UiHelpers.dp(context, 6) }
                    setOnClickListener {
                        val curIdx = account.profiles.indexOfFirst { it.profileIndex == account.activeProfileIndex }.coerceAtLeast(0)
                        UiHelpers.showTvPickerDialog(
                            context = this@MainActivity,
                            title = "Switch Nuvio Profile",
                            options = account.profiles.map { it.name },
                            selectedIndex = curIdx,
                            restoreFocusTo = this
                        ) { picked ->
                            val prof = account.profiles[picked]
                            TankStorage.saveAccountSession(this@MainActivity, account.copy(activeProfileIndex = prof.profileIndex))
                            Toast.makeText(this@MainActivity, "Syncing ${prof.name}...", Toast.LENGTH_SHORT).show()
                            scope.launch {
                                val res = NuvioCloudSync.syncAll(this@MainActivity)
                                Toast.makeText(this@MainActivity, res.summary, Toast.LENGTH_LONG).show()
                                renderAddons()
                            }
                        }
                    }
                })
            }

            accCard.addView(Button(this).apply {
                text = "Sync"
                isAllCaps = false
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 11.5f
                background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
                val h = UiHelpers.dp(context, 10)
                val v = UiHelpers.dp(context, 6)
                setPadding(h, v, h, v)
                setOnClickListener {
                    Toast.makeText(this@MainActivity, "Syncing Nuvio Cloud...", Toast.LENGTH_SHORT).show()
                    scope.launch {
                        val res = NuvioCloudSync.syncAll(this@MainActivity)
                        Toast.makeText(this@MainActivity, res.summary, Toast.LENGTH_LONG).show()
                        renderAddons()
                    }
                }
            })
        }
        rightCol.addView(accCard)

        val addons = TankStorage.getAddons(this)
        rightCol.addView(TextView(this).apply {
            text = "Installed Addons (${addons.size})"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 16f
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
                val p = UiHelpers.dp(context, 11)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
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
    // SETTINGS: In-Place Value Updates (Zero Scroll Reset / Zero Focus Jump!)
    // =========================================================================

    private fun renderSettings() {
        contentHost.removeAllViews()
        val scroll = ScrollView(this).apply {
            val pad = UiHelpers.dp(context, 20)
            setPadding(pad, UiHelpers.dp(context, 16), pad, pad)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        col.addView(TextView(this).apply {
            text = "Settings"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 12))
        })

        fun addSettingRow(
            title: String,
            subtitle: String,
            valueProvider: () -> String,
            onClick: (rowView: View, refreshValue: () -> Unit) -> Unit
        ) {
            val valTv = TextView(this).apply {
                text = valueProvider()
                setTextColor(ThemeColors.ACCENT)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            }
            val refreshValue = { valTv.text = valueProvider() }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.focusableBg(context)
                isFocusable = true
                val p = UiHelpers.dp(context, 12)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(context, 8) }
                setOnClickListener { onClick(this, refreshValue) }
            }
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { rightMargin = UiHelpers.dp(context, 12) }
            }
            left.addView(TextView(this).apply {
                text = title
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            })
            left.addView(TextView(this).apply {
                text = subtitle
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 11.5f
            })
            row.addView(left)
            row.addView(valTv)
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
            "Preferred Audio Language",
            "Automatically selects this language track & ranks matching streams higher",
            {
                val cur = TankStorage.getSettings(this).preferredAudioLang
                audioLangs.firstOrNull { it.first == cur }?.second ?: cur.uppercase()
            }
        ) { row, refresh ->
            val cur = TankStorage.getSettings(this).preferredAudioLang
            val curIdx = audioLangs.indexOfFirst { it.first == cur }.coerceAtLeast(0)
            UiHelpers.showTvPickerDialog(
                this, "Preferred Audio Language", audioLangs.map { it.second }, curIdx, row
            ) { idx ->
                TankStorage.updateSettings(this) { it.copy(preferredAudioLang = audioLangs[idx].first) }
                refresh()
            }
        }

        addSettingRow(
            "Skip Audio Description (AD) & Commentary",
            "Filters out visually-impaired narration and commentary tracks automatically",
            { if (TankStorage.getSettings(this).skipAudioDescription) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(skipAudioDescription = !it.skipAudioDescription) }
            refresh()
        }

        val subLangs = listOf(
            "en" to "English",
            "off" to "Off (Disabled)",
            "es" to "Spanish",
            "fr" to "French",
            "ar" to "Arabic",
            "auto" to "Stream Default"
        )
        addSettingRow(
            "Preferred Subtitle Language",
            "Default embedded subtitle language when a stream begins",
            {
                val cur = TankStorage.getSettings(this).preferredSubLang
                subLangs.firstOrNull { it.first == cur }?.second ?: cur.uppercase()
            }
        ) { row, refresh ->
            val cur = TankStorage.getSettings(this).preferredSubLang
            val curIdx = subLangs.indexOfFirst { it.first == cur }.coerceAtLeast(0)
            UiHelpers.showTvPickerDialog(
                this, "Preferred Subtitle Language", subLangs.map { it.second }, curIdx, row
            ) { idx ->
                TankStorage.updateSettings(this) { it.copy(preferredSubLang = subLangs[idx].first) }
                refresh()
            }
        }

        val subSizes = listOf(14f, 16f, 18f, 20f, 22f, 24f, 28f)
        addSettingRow(
            "Subtitle Font Size",
            "Direct size picker for ExoPlayer captions",
            { "${TankStorage.getSettings(this).subtitleSizeSp.toInt()}sp" }
        ) { row, refresh ->
            val cur = TankStorage.getSettings(this).subtitleSizeSp.toInt()
            val curIdx = subSizes.indexOfFirst { it.toInt() == cur }.coerceAtLeast(0)
            UiHelpers.showTvPickerDialog(
                this, "Subtitle Font Size", subSizes.map { "${it.toInt()}sp" }, curIdx, row
            ) { idx ->
                TankStorage.updateSettings(this) { it.copy(subtitleSizeSp = subSizes[idx]) }
                refresh()
            }
        }

        addSettingRow(
            "Subtitle Text Color",
            "Choose Crisp White or Cinema Yellow captions",
            { if (TankStorage.getSettings(this).subtitleYellow) "Cinema Yellow" else "Crisp White" }
        ) { row, refresh ->
            val curIdx = if (TankStorage.getSettings(this).subtitleYellow) 1 else 0
            UiHelpers.showTvPickerDialog(
                this, "Subtitle Color", listOf("Crisp White", "Cinema Yellow"), curIdx, row
            ) { idx ->
                TankStorage.updateSettings(this) { it.copy(subtitleYellow = idx == 1) }
                refresh()
            }
        }

        val edgeStyles = listOf("Crisp Outline (No Box)", "Drop Shadow (No Box)", "Subtle Translucent Box")
        addSettingRow(
            "Subtitle Edge & Background Style",
            "Removes the clunky solid black caption box",
            { edgeStyles.getOrElse(TankStorage.getSettings(this).subtitleEdgeStyle) { edgeStyles[0] } }
        ) { row, refresh ->
            val curIdx = TankStorage.getSettings(this).subtitleEdgeStyle.coerceIn(0, 2)
            UiHelpers.showTvPickerDialog(this, "Subtitle Style", edgeStyles, curIdx, row) { idx ->
                TankStorage.updateSettings(this) { it.copy(subtitleEdgeStyle = idx) }
                refresh()
            }
        }

        val volPresets = listOf(25, 50, 75, 100, 125, 150, 175, 200)
        addSettingRow(
            "Default App Volume (Bluetooth-Safe)",
            "0–100% perceptual attenuation • 105–200% software boost (+12 dB)",
            { "${TankStorage.getSettings(this).appVolumePercent}%" }
        ) { row, refresh ->
            val cur = TankStorage.getSettings(this).appVolumePercent
            val curIdx = volPresets.indices.minByOrNull { kotlin.math.abs(volPresets[it] - cur) } ?: 3
            UiHelpers.showTvPickerDialog(
                this,
                "Default App Volume",
                volPresets.map { if (it > 100) "$it% (Boost +${it - 100}%)" else "$it%" },
                curIdx,
                row
            ) { idx ->
                TankStorage.updateSettings(this) { it.copy(appVolumePercent = volPresets[idx]) }
                refresh()
            }
        }

        addSettingRow(
            "Night / Dialogue Mode (EQ)",
            "Cuts bass rumble (-7 dB) and lifts dialogue clarity (+4.5 dB)",
            { if (TankStorage.getSettings(this).nightMode) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(nightMode = !it.nightMode) }
            refresh()
        }

        addSettingRow(
            "Hardware-Aware Stream Sorting",
            "Ranks 1080p/720p H.264 & preferred language above 4K/10-bit HEVC or foreign dubs",
            { if (TankStorage.getSettings(this).hardwareAwareSort) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(hardwareAwareSort = !it.hardwareAwareSort) }
            refresh()
        }

        addSettingRow(
            "Auto-Failover on Decode Error / Slideshow",
            "Automatically tries the next compatible stream if decode fails or drops frames",
            { if (TankStorage.getSettings(this).autoFailover) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(autoFailover = !it.autoFailover) }
            refresh()
        }

        addSettingRow(
            "Playback Engine",
            "Internal ExoPlayer includes FFmpeg audio, 0–200% volume & clean subtitles",
            { if (TankStorage.getSettings(this).useExternalPlayer) "External Player" else "Internal ExoPlayer" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(useExternalPlayer = !it.useExternalPlayer) }
            refresh()
        }

        addSettingRow(
            "Clear Poster & Live TV Cache",
            "Frees RAM if the stick feels sluggish after long browsing sessions",
            { "Run" }
        ) { _, _ ->
            Coil.imageLoader(this).memoryCache?.clear()
            LiveTvEngine.clearCache()
            Toast.makeText(this, "Caches cleared", Toast.LENGTH_SHORT).show()
        }

        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val availMb = mi.availMem / (1024 * 1024)
        val totalMb = mi.totalMem / (1024 * 1024)

        col.addView(TextView(this).apply {
            text = "Device: ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • RAM: ${availMb}MB free / ${totalMb}MB total • Nuvio Tank v0.4"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
            setPadding(UiHelpers.dp(context, 4), UiHelpers.dp(context, 12), 0, 0)
        })

        scroll.addView(col)
        contentHost.addView(scroll)
    }

    // =========================================================================
    // Helpers: Detail Navigation, Config Server, Dark Manual Addon Dialog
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
                        Toast.makeText(this@MainActivity, "Updated from phone", Toast.LENGTH_SHORT).show()
                        if (activeSection == Section.ADDONS || activeSection == Section.SETTINGS) {
                            renderCurrentSection()
                        }
                    }
                }.also { it.start() }
            }
            withContext(Dispatchers.Main) {
                result.onSuccess {
                    server = it
                    serverStatus = "Server active on port 8765"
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

    private fun showManualAddonDialog(restoreFocusTo: View) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiHelpers.roundedBg(this@MainActivity, ThemeColors.BG_RAIL, ThemeColors.ACCENT, 1, 12)
            val p = UiHelpers.dp(context, 18)
            setPadding(p, p, p, p)
        }
        panel.addView(TextView(this).apply {
            text = "Install Addon Manifest"
            setTextColor(ThemeColors.ACCENT)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })

        val input = EditText(this).apply {
            hint = "https://.../manifest.json"
            setHintTextColor(ThemeColors.TEXT_SECONDARY)
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 13.5f
            setSingleLine(true)
            background = UiHelpers.focusableBg(context)
            val p = UiHelpers.dp(context, 10)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(UiHelpers.dp(context, 380), ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = UiHelpers.dp(context, 12) }
        }
        panel.addView(input)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 14)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
            setOnClickListener { dialog.dismiss() }
        })
        btnRow.addView(Button(this).apply {
            text = "Install"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 14)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            setOnClickListener {
                val entered = input.text.toString()
                dialog.dismiss()
                installAddonUrl(entered)
            }
        })
        panel.addView(btnRow)

        dialog.setContentView(panel)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setOnDismissListener { restoreFocusTo.post { restoreFocusTo.requestFocus() } }
        dialog.show()
        input.post { input.requestFocus() }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(adbAddonReceiver) }
        server?.stop()
        scope.cancel()
    }

    // =========================================================================
    // Adapters: Home Rows, Poster Grid, Live TV, Calendar, YouTube Grid
    // =========================================================================

    private class HomeRowsAdapter(
        private val onFocus: (RowCard) -> Unit,
        private val onClick: (RowCard) -> Unit
    ) : RecyclerView.Adapter<HomeRowsAdapter.RowVH>() {

        private var rows: List<HomeRow> = emptyList()

        fun submit(newRows: List<HomeRow>) {
            rows = newRows
            notifyDataSetChanged()
        }

        class RowVH(
            val root: LinearLayout,
            val title: TextView,
            val rv: RecyclerView,
            val cardAdapter: HorizontalCardAdapter
        ) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val ctx = parent.context
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 14) }
            }
            val tv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(UiHelpers.dp(ctx, 4), 0, 0, UiHelpers.dp(ctx, 6))
            }
            val cardAdapter = HorizontalCardAdapter(onFocus, onClick)
            val rv = RecyclerView(ctx).apply {
                layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
                adapter = cardAdapter
                isNestedScrollingEnabled = false
                setItemViewCacheSize(8)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            box.addView(tv)
            box.addView(rv)
            return RowVH(box, tv, rv, cardAdapter)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: RowVH, position: Int) {
            val row = rows[position]
            holder.title.text = row.title
            holder.cardAdapter.submit(row.items)
        }
    }

    private class HorizontalCardAdapter(
        private val onFocus: (RowCard) -> Unit,
        private val onClick: (RowCard) -> Unit
    ) : RecyclerView.Adapter<HorizontalCardAdapter.CardVH>() {

        private var items: List<RowCard> = emptyList()

        fun submit(newItems: List<RowCard>) {
            items = newItems
            notifyDataSetChanged()
        }

        class CardVH(
            val card: LinearLayout,
            val img: ImageView,
            val title: TextView,
            val progTrack: FrameLayout,
            val progFill: View
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
            val ctx = parent.context
            val cardW = UiHelpers.dp(ctx, 122)
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 5)
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(
                    cardW,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(ctx, 10) }
            }
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#141724"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    UiHelpers.dp(ctx, 162)
                )
            }
            val progTrack = FrameLayout(ctx).apply {
                setBackgroundColor(Color.parseColor("#2A2F42"))
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    UiHelpers.dp(ctx, 4)
                ).apply { topMargin = UiHelpers.dp(ctx, 4) }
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

            card.addView(img)
            card.addView(progTrack)
            card.addView(title)
            return CardVH(card, img, title, progTrack, progFill)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: CardVH, position: Int) {
            val item = items[position]
            holder.title.text = item.meta.name
            holder.img.load(item.meta.poster) {
                size(220, 330)
                crossfade(false)
            }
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
            holder.card.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) onFocus(item)
            }
            holder.card.setOnClickListener { onClick(item) }
        }
    }

    private class PosterGridAdapter(
        private val onClick: (MetaItem) -> Unit
    ) : RecyclerView.Adapter<PosterGridAdapter.VH>() {

        private var items: List<MetaItem> = emptyList()

        fun submit(newItems: List<MetaItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        class VH(val card: LinearLayout, val img: ImageView, val title: TextView) :
            RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val pad = UiHelpers.dp(ctx, 5)
                setPadding(pad, pad, pad, pad)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = UiHelpers.dp(ctx, 5)
                    setMargins(m, m, m, m)
                }
            }
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#141724"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    UiHelpers.dp(ctx, 168)
                )
            }
            val title = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 11.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(UiHelpers.dp(ctx, 2), UiHelpers.dp(ctx, 5), UiHelpers.dp(ctx, 2), 0)
            }
            card.addView(img)
            card.addView(title)
            return VH(card, img, title)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.name
            holder.img.load(item.poster) {
                size(220, 330)
                crossfade(false)
            }
            holder.card.setOnClickListener { onClick(item) }
        }
    }

    private class LiveChannelAdapter(
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<LiveChannelAdapter.VH>() {

        private var items: List<LiveChannel> = emptyList()

        fun submit(newItems: List<LiveChannel>) {
            items = newItems
            notifyDataSetChanged()
        }

        class VH(val row: LinearLayout, val nameTv: TextView, val groupTv: TextView) :
            RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 11)
                setPadding(p, UiHelpers.dp(ctx, 9), p, UiHelpers.dp(ctx, 9))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 6) }
            }
            val nameTv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val groupTv = TextView(ctx).apply {
                setTextColor(ThemeColors.ACCENT)
                textSize = 11f
                setPadding(UiHelpers.dp(ctx, 10), 0, 0, 0)
            }
            row.addView(nameTv)
            row.addView(groupTv)
            return VH(row, nameTv, groupTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = items[position]
            holder.nameTv.text = ch.name
            holder.groupTv.text = ch.group
            holder.row.setOnClickListener { onClick(position) }
        }
    }

    private class CalendarAdapter(
        private val onClick: (CalendarEntry) -> Unit
    ) : RecyclerView.Adapter<CalendarAdapter.VH>() {

        private var items: List<CalendarEntry> = emptyList()

        fun submit(newItems: List<CalendarEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        class VH(val row: LinearLayout, val dateTv: TextView, val titleTv: TextView) :
            RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 11)
                setPadding(p, UiHelpers.dp(ctx, 9), p, UiHelpers.dp(ctx, 9))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 7) }
            }
            val dateTv = TextView(ctx).apply {
                setTextColor(ThemeColors.ACCENT)
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
            }
            val titleTv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13.5f
                setPadding(0, UiHelpers.dp(ctx, 2), 0, 0)
            }
            row.addView(dateTv)
            row.addView(titleTv)
            return VH(row, dateTv, titleTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val e = items[position]
            holder.dateTv.text = e.dateLabel
            holder.titleTv.text = "${e.show.name}  •  S${e.episode.season}E${e.episode.episode}: ${e.episode.title}"
            holder.row.setOnClickListener { onClick(e) }
        }
    }

    private class YouTubeGridAdapter(
        private val onClick: (YouTubeVideoItem) -> Unit
    ) : RecyclerView.Adapter<YouTubeGridAdapter.VH>() {

        private var items: List<YouTubeVideoItem> = emptyList()

        fun submit(newItems: List<YouTubeVideoItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        class VH(
            val card: LinearLayout,
            val thumb: ImageView,
            val durBadge: TextView,
            val title: TextView,
            val channel: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val pad = UiHelpers.dp(ctx, 6)
                setPadding(pad, pad, pad, pad)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = UiHelpers.dp(ctx, 5)
                    setMargins(m, m, m, m)
                }
            }

            val thumbBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    UiHelpers.dp(ctx, 118)
                )
            }
            val thumb = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#141724"))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val durBadge = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                background = UiHelpers.roundedBg(ctx, Color.parseColor("#CC0B0C12"), radiusDp = 4)
                val h = UiHelpers.dp(ctx, 5)
                val v = UiHelpers.dp(ctx, 2)
                setPadding(h, v, h, v)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END
                ).apply {
                    rightMargin = UiHelpers.dp(ctx, 5)
                    bottomMargin = UiHelpers.dp(ctx, 5)
                }
            }
            thumbBox.addView(thumb)
            thumbBox.addView(durBadge)

            val title = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(UiHelpers.dp(ctx, 2), UiHelpers.dp(ctx, 6), UiHelpers.dp(ctx, 2), 0)
            }
            val channel = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(UiHelpers.dp(ctx, 2), UiHelpers.dp(ctx, 2), UiHelpers.dp(ctx, 2), 0)
            }

            card.addView(thumbBox)
            card.addView(title)
            card.addView(channel)
            return VH(card, thumb, durBadge, title, channel)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            holder.channel.text = listOf(item.channelName, item.metaLine)
                .filter { it.isNotBlank() }
                .joinToString(" • ")
            holder.durBadge.text = if (item.isLive) "LIVE" else UiHelpers.formatDurationSec(item.durationSec)
            holder.durBadge.background = UiHelpers.roundedBg(
                holder.card.context,
                if (item.isLive) ThemeColors.DANGER else Color.parseColor("#CC0B0C12"),
                radiusDp = 4
            )
            holder.thumb.load(item.thumbnailUrl) {
                size(320, 180)
                crossfade(false)
            }
            holder.card.setOnClickListener { onClick(item) }
        }
    }
}
