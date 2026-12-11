package com.nuvio.tank

import android.app.ActivityManager
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.Coil
import coil.load
import coil.request.ImageRequest
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class MainActivity : AppCompatActivity() {

    private enum class Section(val icon: String, val label: String) {
        HOME("🏠", "Home"),
        MOVIES("🎬", "Movies"),
        SERIES("📺", "Series"),
        SEARCH("🔍", "Search"),
        LIVE_TV("📡", "Live TV"),
        YOUTUBE("▶", "YouTube"),
        CALENDAR("📅", "Calendar"),
        LIBRARY("★", "Library"),
        SETTINGS("⚙", "Settings")
    }

    private enum class SettingsPage(val title: String, val subtitle: String) {
        HUB("Settings", "Choose a category"),
        HOME_LAYOUT("Home Layout", "Hero banner, Cinemeta, individual addon catalogs & unreleased filter"),
        COLLECTIONS("Collections", "Toggle Nuvio Cloud / imported folder collections on Home"),
        PLAYBACK("Playback, Audio & Subtitles", "Movies/TV & Anime audio, subtitles, Smart Skip & SponsorBlock"),
        LIVE_TV("Live TV (IPTV)", "Sidebar visibility, Hide 4K channels for Fire TV Stick & EPG cache"),
        ACCOUNTS("Accounts, QR & Addons", "1-Tap Nuvio Cloud QR, Local Phone Dashboard QR & addon priority"),
        SYSTEM("Appearance, Network & System", "Accent color, DNS over HTTPS, caches & device diagnostics")
    }

    private val scope = MainScope()
    private var loadJob: Job? = null
    private var clockJob: Job? = null
    private var server: PhoneConfigServer? = null
    private var serverIp: String = "check-wifi"
    private var serverStatus: String = "Starting..."

    private var activeSection = Section.HOME
    private var activeSettingsPage = SettingsPage.HUB
    private var lastSettingsHubFocusPage = SettingsPage.HOME_LAYOUT
    private var editingCollectionId: String? = null
    private var activeCollectionFolder: Pair<String, NuvioCollectionFolder>? = null

    private var cachedLanQrUrl: String = ""
    private var cachedLanQrBitmap: Bitmap? = null

    private val navButtons = mutableMapOf<Section, Button>()
    private val railGroupHeaders = mutableListOf<TextView>()
    private var railExpanded = true
    private lateinit var rootLayout: TvRootLayout
    private lateinit var railScroll: ScrollView
    private lateinit var brandTv: TextView
    private lateinit var contentHost: FrameLayout
    private lateinit var clockProfileTv: TextView
    private var currentSectionEntryTarget: (() -> View?)? = null
    private var liveFastJumpAction: ((Int) -> Unit)? = null

    // Non-destructive Home refresh tracking
    private var hasCompletedInitialResume = false
    private var homeRowsAdapter: HomeRowsAdapter? = null
    private var cachedHomeCatalogRows: List<HomeRow> = emptyList()

    // Focused context target for ☰ Menu button on cards & channels
    private var focusedCardAction: (() -> Unit)? = null

    private val adbAddonReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val rawUrl = intent.getStringExtra("url") ?: return
            installAddonUrl(rawUrl)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeColors.applyAccent(TankStorage.getSettings(this).accentColor)

        rootLayout = TvRootLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            setBackgroundColor(ThemeColors.BG_ROOT)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        railScroll = ScrollView(this).apply {
            setBackgroundColor(ThemeColors.BG_RAIL)
            isVerticalScrollBarEnabled = false
            isFocusable = false
            isFocusableInTouchMode = false
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(context, 178),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padH = UiHelpers.dp(context, 10)
            val padV = UiHelpers.dp(context, 14)
            setPadding(padH, padV, padH, padV)
        }

        brandTv = TextView(this).apply {
            text = "NUVIO TANK"
            setTextColor(ThemeColors.ACCENT)
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(UiHelpers.dp(context, 8), 0, 0, UiHelpers.dp(context, 2))
        }
        clockProfileTv = TextView(this).apply {
            text = "v0.8.4"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 10.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(UiHelpers.dp(context, 8), 0, 0, UiHelpers.dp(context, 8))
        }
        rail.addView(brandTv)
        rail.addView(clockProfileTv)

        fun addRailGroup(label: String, sections: List<Section>) {
            val hdr = TextView(this).apply {
                text = label
                setTextColor(ThemeColors.TEXT_MUTED)
                textSize = 9.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(UiHelpers.dp(context, 9), UiHelpers.dp(context, 6), 0, UiHelpers.dp(context, 3))
            }
            railGroupHeaders.add(hdr)
            rail.addView(hdr)
            sections.forEach { section ->
                val btn = Button(this).apply {
                    text = "${section.icon}  ${section.label}"
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(ThemeColors.TEXT_PRIMARY)
                    textSize = 12.5f
                    maxLines = 1
                    isFocusable = true
                    val h = UiHelpers.dp(context, 10)
                    val v = UiHelpers.dp(context, 6)
                    setPadding(h, v, h, v)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = UiHelpers.dp(context, 3) }
                    setOnFocusChangeListener { _, hasFocus ->
                        if (hasFocus) focusedCardAction = null
                    }
                    setOnClickListener { switchSection(section) }
                }
                navButtons[section] = btn
                rail.addView(btn)
            }
        }

        addRailGroup("BROWSE", listOf(Section.HOME, Section.MOVIES, Section.SERIES, Section.SEARCH))
        addRailGroup("LIVE & VIDEO", listOf(Section.LIVE_TV, Section.YOUTUBE, Section.CALENDAR))
        addRailGroup("MY NUVIO", listOf(Section.LIBRARY, Section.SETTINGS))
        applyLiveTvVisibility()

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

        rootLayout.addView(railScroll)
        rootLayout.addView(divider)
        rootLayout.addView(contentHost)
        rootLayout.railContainer = railScroll
        rootLayout.contentContainer = contentHost
        rootLayout.resolveSidebarTarget = { navButtons[activeSection] }
        rootLayout.resolveContentEntryTarget = { currentSectionEntryTarget?.invoke() }
        rootLayout.onSidebarFocusStateChanged = { expanded -> applyRailExpandedState(expanded) }
        setContentView(rootLayout)

        ContextCompat.registerReceiver(
            this,
            adbAddonReceiver,
            IntentFilter("com.nuvio.tank.ADD_ADDON"),
            ContextCompat.RECEIVER_EXPORTED
        )

        startClockLoop()
        startConfigServer()

        PlayerRemoteBus.onRemoteSearch = { mode, query ->
            runOnUiThread {
                loadJob?.cancel()
                homeRowsAdapter = null
                focusedCardAction = null
                activeCollectionFolder = null
                contentHost.removeAllViews()
                if (mode == "youtube") {
                    activeSection = Section.YOUTUBE
                    updateRailStyles()
                    renderYouTube(initialSearch = query)
                } else {
                    activeSection = Section.SEARCH
                    updateRailStyles()
                    renderSearch(initialQuery = query)
                }
            }
        }

        // Background Nuvio Cloud Sync + Continue Watching hydration on launch
        scope.launch(Dispatchers.IO) {
            if (TankStorage.getAccountSession(this@MainActivity) != null) {
                NuvioCloudSync.syncAllSync(this@MainActivity)
                NuvioCloudSync.hydrateMissingProgressMeta(this@MainActivity)
                withContext(Dispatchers.Main) {
                    updateClockAndProfile()
                    if (activeSection == Section.HOME && activeCollectionFolder == null) {
                        refreshHomeRowsInPlace()
                    }
                }
            } else {
                TankStorage.refreshAddonManifests(this@MainActivity)
            }
        }

        switchSection(Section.HOME)
        navButtons[Section.HOME]?.requestFocus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val browseType = intent.getStringExtra("open_browse_type")
        val browseGenre = intent.getStringExtra("open_browse_genre")
        if (!browseType.isNullOrBlank()) {
            val isSeriesLike = MediaClassifier.isSeriesLike(browseType)
            activeSection = if (isSeriesLike) Section.SERIES else Section.MOVIES
            activeCollectionFolder = null
            updateRailStyles()
            loadJob?.cancel()
            homeRowsAdapter = null
            focusedCardAction = null
            contentHost.removeAllViews()
            renderBrowseGrid(if (isSeriesLike) "series" else "movie", initialGenre = browseGenre ?: "All")
        }
    }

    override fun onResume() {
        super.onResume()
        updateClockAndProfile()
        if (!hasCompletedInitialResume) {
            hasCompletedInitialResume = true
            return
        }
        when (activeSection) {
            Section.HOME -> if (activeCollectionFolder == null) refreshHomeRowsInPlace()
            Section.LIBRARY -> renderLibrary()
            else -> Unit
        }
    }

    override fun onStop() {
        super.onStop()
        // Stop background catalog / EPG / Calendar fetches when PlayerActivity or DetailActivity opens
        loadJob?.cancel()
        YouTubeStreamPrefetcher.cancelPendingFocus()
    }

    private fun isInSidebar(view: View?): Boolean = rootLayout.isInRail(view)

    private fun leftEdgeToSidebar(): View? = rootLayout.unlockAndGetSidebarTarget()

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            focusedCardAction?.let {
                it.invoke()
                return true
            }
        }
        if (activeSection == Section.LIVE_TV && !isInSidebar(currentFocus)) {
            if (keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
                liveFastJumpAction?.invoke(+25)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
                liveFastJumpAction?.invoke(-25)
                return true
            }
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val delta = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 5 else -5
            val updated = TankStorage.updateSettings(this) {
                it.copy(appVolumePercent = (it.appVolumePercent + delta).coerceIn(0, 200))
            }
            UiHelpers.showQuickToast(this, "Default App Volume: ${updated.appVolumePercent}%")
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            // 1. Inside a Collection folder view -> return cleanly to Home
            if (activeSection == Section.HOME && activeCollectionFolder != null) {
                activeCollectionFolder = null
                renderHome()
                return true
            }
            // 2. Inside a Collection's Folder Manager -> return to Collections list
            if (activeSection == Section.SETTINGS && activeSettingsPage == SettingsPage.COLLECTIONS && editingCollectionId != null) {
                editingCollectionId = null
                renderSettingsCollections()
                return true
            }
            // 3. Inside a Settings sub-page -> return cleanly to Settings Hub
            if (activeSection == Section.SETTINGS && activeSettingsPage != SettingsPage.HUB) {
                openSettingsPage(SettingsPage.HUB)
                return true
            }
            val focused = currentFocus
            val inRail = isInSidebar(focused)
            if (!inRail) {
                rootLayout.focusSidebar()
                return true
            }
            if (activeSection != Section.HOME) {
                switchSection(Section.HOME)
                rootLayout.focusSidebar(navButtons[Section.HOME])
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun startClockLoop() {
        clockJob?.cancel()
        clockJob = scope.launch {
            while (true) {
                updateClockAndProfile()
                delay(30_000L)
            }
        }
    }

    private fun updateClockAndProfile() {
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val acc = TankStorage.getAccountSession(this)
        val profName = acc?.profiles?.firstOrNull { it.profileIndex == acc.activeProfileIndex }?.name
        clockProfileTv.text = if (!profName.isNullOrBlank()) "$time  •  $profName" else "$time  •  v0.8.4"
    }

    private fun applyRailExpandedState(expanded: Boolean) {
        val shouldExpand = expanded || !TankStorage.getSettings(this).autoCollapseSidebar
        if (railExpanded == shouldExpand) return
        railExpanded = shouldExpand
        val targetW = if (shouldExpand) UiHelpers.dp(this, 178) else UiHelpers.dp(this, 58)
        railScroll.layoutParams = LinearLayout.LayoutParams(targetW, ViewGroup.LayoutParams.MATCH_PARENT)
        brandTv.text = if (shouldExpand) "NUVIO TANK" else "NT"
        brandTv.gravity = if (shouldExpand) Gravity.START else Gravity.CENTER_HORIZONTAL
        brandTv.setPadding(if (shouldExpand) UiHelpers.dp(this, 8) else 0, 0, 0, UiHelpers.dp(this, 2))
        clockProfileTv.visibility = if (shouldExpand) View.VISIBLE else View.GONE
        railGroupHeaders.forEach { it.visibility = if (shouldExpand) View.VISIBLE else View.GONE }
        navButtons.forEach { (sec, btn) ->
            btn.text = if (shouldExpand) "${sec.icon}  ${sec.label}" else sec.icon
            btn.gravity = if (shouldExpand) (Gravity.START or Gravity.CENTER_VERTICAL) else Gravity.CENTER
            val h = if (shouldExpand) UiHelpers.dp(this, 10) else UiHelpers.dp(this, 2)
            val v = UiHelpers.dp(this, 6)
            btn.setPadding(h, v, h, v)
        }
        railScroll.requestLayout()
    }

    private fun applyLiveTvVisibility() {
        val show = TankStorage.getSettings(this).showLiveTvTab
        navButtons[Section.LIVE_TV]?.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun switchSection(section: Section, settingsSubPage: SettingsPage = SettingsPage.HUB) {
        if (activeSection == Section.YOUTUBE && section != Section.YOUTUBE) {
            YouTubeStreamPrefetcher.cancelPendingFocus()
        }
        activeSection = section
        activeCollectionFolder = null
        editingCollectionId = null
        if (section == Section.SETTINGS) activeSettingsPage = settingsSubPage
        updateRailStyles()
        renderCurrentSection()
    }

    private fun openSettingsPage(page: SettingsPage) {
        activeSection = Section.SETTINGS
        if (page != SettingsPage.HUB) lastSettingsHubFocusPage = page
        editingCollectionId = null
        activeSettingsPage = page
        updateRailStyles()
        renderCurrentSection()
    }

    private fun updateRailStyles() {
        brandTv.setTextColor(ThemeColors.ACCENT)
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
        focusedCardAction = null
        liveFastJumpAction = null
        currentSectionEntryTarget = null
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
            Section.SETTINGS -> renderSettingsRouter()
        }
    }

    // =========================================================================
    // HOME: Continue Watching + Synced Collections + Configurable Catalogs
    // =========================================================================

    private sealed class HomeRow {
        data class MediaRow(val title: String, val items: List<RowCard>) : HomeRow()
        data class CollectionRow(val collection: NuvioCollection) : HomeRow()
    }

    private data class RowCard(val meta: MetaItem, val progress: WatchProgress? = null)

    private fun buildContinueWatchingRow(): List<HomeRow> {
        if (!TankStorage.getSettings(this).showContinueWatchingOnHome) return emptyList()
        val cw = TankStorage.getContinueWatching(this).filterNot { it.isCompleted }
        if (cw.isEmpty()) return emptyList()
        return listOf(
            HomeRow.MediaRow(
                "Continue Watching",
                cw.map { w ->
                    val label = w.name.ifBlank {
                        if (w.season > 0) "${w.contentId} (S${w.season}E${w.episode})" else w.contentId
                    }
                    RowCard(MetaItem(w.contentId, w.type, label, w.poster), w)
                }
            )
        )
    }

    private fun buildCollectionRows(): List<HomeRow> {
        if (!TankStorage.getSettings(this).showCollectionsOnHome) return emptyList()
        val cols = TankStorage.getCollections(this)
            .filter { it.enabled }
            .map { col -> col.copy(folders = col.folders.filter { it.enabled }) }
            .filter { it.folders.isNotEmpty() }
            .sortedByDescending { it.pinned }
        return cols.map { HomeRow.CollectionRow(it) }
    }

    private fun refreshHomeRowsInPlace() {
        val adapter = homeRowsAdapter ?: return
        adapter.submit(buildContinueWatchingRow() + buildCollectionRows() + cachedHomeCatalogRows)
    }

    private fun showCardContextMenu(card: RowCard, anchor: View?, onModified: () -> Unit) {
        val inLib = TankStorage.isInLibrary(this, card.meta.id)
        val inCw = card.progress != null || TankStorage.getProgressForContent(this, card.meta.id) != null
        val opts = mutableListOf("Open Details")
        if (inCw) opts.add("Remove from Continue Watching")
        opts.add("Mark as Watched")
        opts.add(if (inLib) "Remove from Library" else "+ Add to Library")

        UiHelpers.showTvPickerDialog(
            context = this,
            title = card.meta.name,
            options = opts,
            selectedIndex = 0,
            restoreFocusTo = anchor
        ) { idx ->
            when (opts[idx]) {
                "Open Details" -> openDetail(card.meta)
                "Remove from Continue Watching" -> {
                    TankStorage.removeContinueWatching(this, card.meta.id)
                    UiHelpers.showQuickToast(this, "Removed from Continue Watching")
                    onModified()
                }
                "Mark as Watched" -> {
                    val w = card.progress
                    TankStorage.markContentWatched(
                        context = this,
                        contentId = card.meta.id,
                        type = card.meta.type,
                        name = card.meta.name,
                        poster = card.meta.poster,
                        videoId = w?.videoId ?: card.meta.id,
                        season = w?.season ?: 0,
                        episode = w?.episode ?: 0,
                        episodeTitle = w?.episodeTitle ?: ""
                    )
                    UiHelpers.showQuickToast(this, "Marked as watched")
                    onModified()
                }
                else -> {
                    val added = TankStorage.toggleLibrary(
                        this,
                        LibraryEntry(card.meta.id, card.meta.type, card.meta.name, card.meta.poster, card.meta.releaseInfo)
                    )
                    UiHelpers.showQuickToast(this, if (added) "Added to Library" else "Removed from Library")
                    onModified()
                }
            }
        }
    }

    private fun homeCacheSignature(s: TankSettings): String =
        "${s.showCinemetaOnHome}|${s.showPopularMoviesOnHome}|${s.showPopularSeriesOnHome}|${s.showAddonCatalogsOnHome}|${s.hideUnreleasedOnHome}|${s.hiddenHomeCatalogKeys.sorted().joinToString(",")}"

    private fun saveHomeCatalogRowsToDisk(settings: TankSettings, rows: List<HomeRow>) {
        val sig = homeCacheSignature(settings)
        scope.launch(Dispatchers.IO) {
            val arr = JSONArray()
            rows.filterIsInstance<HomeRow.MediaRow>().take(14).forEach { row ->
                val itemsArr = JSONArray()
                row.items.take(20).forEach { card ->
                    val m = card.meta
                    itemsArr.put(
                        JSONObject()
                            .put("id", m.id)
                            .put("type", m.type)
                            .put("name", m.name)
                            .put("poster", m.poster ?: "")
                            .put("desc", m.description.take(220))
                            .put("rel", m.releaseInfo)
                            .put("rating", m.imdbRating)
                    )
                }
                arr.put(JSONObject().put("title", row.title).put("items", itemsArr))
            }
            val root = JSONObject().put("sig", sig).put("rows", arr)
            TankStorage.saveHomeRowsCacheJson(this@MainActivity, root.toString())
        }
    }

    private fun loadHomeCatalogRowsFromDisk(settings: TankSettings): List<HomeRow> {
        val raw = TankStorage.loadHomeRowsCacheJson(this) ?: return emptyList()
        val expectedSig = homeCacheSignature(settings)
        return runCatching {
            val root = JSONObject(raw)
            if (root.optString("sig") != expectedSig) return@runCatching emptyList()
            val arr = root.optJSONArray("rows") ?: return@runCatching emptyList()
            val out = mutableListOf<HomeRow>()
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val title = r.optString("title")
                if (title.isBlank()) continue
                val itemsArr = r.optJSONArray("items") ?: continue
                val cards = mutableListOf<RowCard>()
                for (j in 0 until itemsArr.length()) {
                    val m = itemsArr.optJSONObject(j) ?: continue
                    val id = m.optString("id")
                    if (id.isBlank()) continue
                    cards.add(
                        RowCard(
                            MetaItem(
                                id = id,
                                type = m.optString("type", "movie"),
                                name = m.optString("name", "Untitled"),
                                poster = m.optString("poster").takeIf { it.startsWith("http", true) },
                                description = m.optString("desc", ""),
                                releaseInfo = m.optString("rel", ""),
                                imdbRating = m.optString("rating", "")
                            )
                        )
                    )
                }
                if (cards.isNotEmpty()) out.add(HomeRow.MediaRow(title, cards))
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun prefetchHomeRowPosters(rows: List<HomeRow>) {
        val loader = Coil.imageLoader(this)
        rows.take(3).forEach { row ->
            when (row) {
                is HomeRow.MediaRow -> row.items.take(8).forEach { card ->
                    val url = card.meta.poster ?: return@forEach
                    loader.enqueue(ImageRequest.Builder(this).data(url).size(220, 330).build())
                }
                is HomeRow.CollectionRow -> row.collection.folders.take(6).forEach { folder ->
                    val url = folder.coverImageUrl ?: return@forEach
                    loader.enqueue(ImageRequest.Builder(this).data(url).size(360, 200).build())
                }
            }
        }
    }

    private fun renderHome() {
        contentHost.removeAllViews()
        val settings = TankStorage.getSettings(this)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 12), pad, UiHelpers.dp(context, 10))
        }

        val heroBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiHelpers.roundedBg(
                context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 10
            )
            val p = UiHelpers.dp(context, 11)
            setPadding(p, UiHelpers.dp(context, 9), p, UiHelpers.dp(context, 9))
            visibility = if (settings.showHeroOnHome) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 11) }
        }

        val heroPoster = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.parseColor("#131622"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(context, 62),
                UiHelpers.dp(context, 90)
            ).apply { rightMargin = UiHelpers.dp(context, 12) }
        }

        val heroTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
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
            text = "D-pad Browse  •  OK Open  •  ☰ Card Options"
            setTextColor(ThemeColors.ACCENT)
            textSize = 11.5f
            setPadding(0, UiHelpers.dp(context, 2), 0, UiHelpers.dp(context, 3))
        }
        val heroDesc = TextView(this).apply {
            text = "Loading home catalogs..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        heroTextCol.addView(heroTitle)
        heroTextCol.addView(heroMeta)
        heroTextCol.addView(heroDesc)

        heroBox.addView(heroPoster)
        heroBox.addView(heroTextCol)

        fun updateHeroForCard(card: RowCard) {
            heroTitle.text = card.meta.name
            val metaParts = buildList {
                add(
                    when {
                        card.meta.type.equals("anime", true) -> "Anime"
                        card.meta.type.equals("series", true) -> "Series"
                        else -> "Movie"
                    }
                )
                if (card.meta.releaseInfo.isNotBlank()) add(card.meta.releaseInfo)
                if (card.meta.imdbRating.isNotBlank()) add("★ ${card.meta.imdbRating}")
                card.progress?.let { w ->
                    if (w.season > 0) add("Resume S${w.season}E${w.episode} (${w.progressPercent}%)")
                    else add("Resume ${UiHelpers.formatDurationMs(w.positionMs)} (${w.progressPercent}%)")
                }
                add("☰ Options")
            }
            heroMeta.text = metaParts.joinToString("  •  ")
            heroDesc.text = card.meta.description.ifBlank { "Press OK to view details and load streams." }
            if (!card.meta.poster.isNullOrBlank()) {
                heroPoster.visibility = View.VISIBLE
                heroPoster.load(card.meta.poster) {
                    size(150, 225)
                    crossfade(false)
                }
            } else {
                heroPoster.visibility = View.GONE
            }
        }

        fun updateHeroForFolder(colTitle: String, folder: NuvioCollectionFolder) {
            heroTitle.text = folder.title
            heroMeta.text = "Collection: $colTitle  •  ${folder.sources.size} catalog source(s)"
            heroDesc.text = folder.subtitle.ifBlank { "Press OK to open ${folder.title} titles." }
            if (!folder.coverImageUrl.isNullOrBlank()) {
                heroPoster.visibility = View.VISIBLE
                heroPoster.load(folder.coverImageUrl) {
                    size(180, 120)
                    crossfade(false)
                }
            } else {
                heroPoster.visibility = View.GONE
            }
        }

        val rowsRecycler = TvSafeRecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            isSidebarView = ::isInSidebar
            onLeftEdgeTarget = ::leftEdgeToSidebar
            allowFocusOutTop = false
            setItemViewCacheSize(8)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val rowsAdapter = HomeRowsAdapter(
            isSidebarCheck = ::isInSidebar,
            onLeftEdgeTarget = ::leftEdgeToSidebar,
            onFocusCard = { card, view ->
                updateHeroForCard(card)
                focusedCardAction = {
                    showCardContextMenu(card, view) { refreshHomeRowsInPlace() }
                }
            },
            onClickCard = { card -> openDetail(card.meta) },
            onLongClickCard = { card, view ->
                showCardContextMenu(card, view) { refreshHomeRowsInPlace() }
            },
            onFocusFolder = { colTitle, folder ->
                focusedCardAction = null
                updateHeroForFolder(colTitle, folder)
            },
            onClickFolder = { colTitle, folder ->
                openCollectionFolder(colTitle, folder)
            }
        )
        homeRowsAdapter = rowsAdapter
        rowsRecycler.adapter = rowsAdapter

        container.addView(heroBox)
        container.addView(rowsRecycler)
        contentHost.addView(container)
        currentSectionEntryTarget = { rowsRecycler }

        if (cachedHomeCatalogRows.isEmpty()) {
            cachedHomeCatalogRows = loadHomeCatalogRowsFromDisk(settings)
        }
        val initialStatic = buildContinueWatchingRow() + buildCollectionRows()
        if (initialStatic.isNotEmpty() || cachedHomeCatalogRows.isNotEmpty()) {
            val initial = initialStatic + cachedHomeCatalogRows
            rowsAdapter.submit(initial)
            prefetchHomeRowPosters(initial)
            (initial.firstOrNull() as? HomeRow.MediaRow)?.items?.firstOrNull()?.let { updateHeroForCard(it) }
            (initial.firstOrNull() as? HomeRow.CollectionRow)?.let { cRow ->
                cRow.collection.folders.firstOrNull()?.let { updateHeroForFolder(cRow.collection.title, it) }
            }
        }

        loadJob = scope.launch {
            val hydrateDef = async { NuvioCloudSync.hydrateMissingProgressMeta(this@MainActivity) }

            val filterItems: (List<MetaItem>) -> List<MetaItem> = { list ->
                if (settings.hideUnreleasedOnHome) list.filterNot { AddonEngine.isLikelyUnreleased(it.releaseInfo) }
                else list
            }

            // Phase 1: Cinemeta core catalogs (skipped cleanly when showCinemetaOnHome == false)
            val coreRows = mutableListOf<HomeRow>()
            if (settings.showCinemetaOnHome) {
                val moviesDef = if (settings.showPopularMoviesOnHome) {
                    async { AddonEngine.fetchCatalog("movie", timeoutSec = 8L) }
                } else null
                val seriesDef = if (settings.showPopularSeriesOnHome) {
                    async { AddonEngine.fetchCatalog("series", timeoutSec = 8L) }
                } else null

                moviesDef?.await()?.let(filterItems)?.take(20)?.takeIf { it.isNotEmpty() }?.let {
                    coreRows.add(HomeRow.MediaRow("Popular Movies", it.map { m -> RowCard(m) }))
                }
                seriesDef?.await()?.let(filterItems)?.take(20)?.takeIf { it.isNotEmpty() }?.let {
                    coreRows.add(HomeRow.MediaRow("Popular Series", it.map { s -> RowCard(s) }))
                }
            }

            hydrateDef.await()
            cachedHomeCatalogRows = coreRows.toList()
            val phase1 = buildContinueWatchingRow() + buildCollectionRows() + cachedHomeCatalogRows
            rowsAdapter.submit(phase1)
            (phase1.firstOrNull() as? HomeRow.MediaRow)?.items?.firstOrNull()?.let { updateHeroForCard(it) }

            // Phase 2: All user-enabled custom addon catalogs (no hard 4-row cap; respects hiddenHomeCatalogKeys)
            if (settings.showAddonCatalogsOnHome) {
                val hidden = settings.hiddenHomeCatalogKeys
                val customCatalogs = TankStorage.getAddons(this@MainActivity)
                    .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA }
                    .flatMap { addon ->
                        addon.catalogs
                            .filter { it.type == "movie" || it.type == "series" || it.type == "anime" }
                            .filter { TankStorage.catalogKey(addon.manifestUrl, it.type, it.id) !in hidden }
                            .map { addon to it }
                    }
                    .take(16)

                if (customCatalogs.isNotEmpty()) {
                    val accumulated = coreRows.toMutableList()
                    for (batch in customCatalogs.chunked(4)) {
                        val batchRows = batch.map { (addon, cat) ->
                            async {
                                val defaultGenre = if (cat.genreRequired) cat.genres.firstOrNull() else null
                                val items = AddonEngine.fetchCatalog(
                                    type = cat.type,
                                    catalogId = cat.id,
                                    baseUrl = addon.baseUrl,
                                    genre = defaultGenre,
                                    timeoutSec = 6L
                                ).let(filterItems).take(20)
                                if (items.isNotEmpty()) {
                                    val typeTag = cat.type.replaceFirstChar { it.uppercase() }
                                    val title = if (cat.name.contains(typeTag, true)) {
                                        "${cat.name} (${addon.name})"
                                    } else {
                                        "${cat.name} - $typeTag (${addon.name})"
                                    }
                                    HomeRow.MediaRow(title, items.map { RowCard(it) })
                                } else null
                            }
                        }.awaitAll().filterNotNull()

                        if (batchRows.isNotEmpty()) {
                            accumulated.addAll(batchRows)
                            cachedHomeCatalogRows = accumulated.toList()
                            rowsAdapter.submit(buildContinueWatchingRow() + buildCollectionRows() + cachedHomeCatalogRows)
                        }
                    }
                }
            }

            if (cachedHomeCatalogRows.isNotEmpty()) {
                saveHomeCatalogRowsToDisk(settings, cachedHomeCatalogRows)
                prefetchHomeRowPosters(buildContinueWatchingRow() + buildCollectionRows() + cachedHomeCatalogRows)
            }

            if (buildContinueWatchingRow().isEmpty() && buildCollectionRows().isEmpty() && cachedHomeCatalogRows.isEmpty()) {
                heroDesc.text = "No rows enabled on Home. Open Settings → Home Layout or Collections."
            }
        }
    }

    // =========================================================================
    // COLLECTION FOLDER BROWSER (Addon + TMDB + Trakt + Sub-List Picker)
    // =========================================================================

    private fun openCollectionFolder(collectionTitle: String, folder: NuvioCollectionFolder) {
        loadJob?.cancel()
        homeRowsAdapter = null
        focusedCardAction = null
        activeCollectionFolder = collectionTitle to folder
        contentHost.removeAllViews()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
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
        val backBtn = Button(this).apply {
            id = View.generateViewId()
            text = "← Home"
            isAllCaps = false
            setTextColor(ThemeColors.ACCENT)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 12) }
            setOnClickListener {
                activeCollectionFolder = null
                renderHome()
            }
        }
        headerRow.addView(backBtn)
        headerRow.addView(TextView(this).apply {
            text = "$collectionTitle  •  ${folder.title}"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        // Sub-list picker when a Kaptain folder contains multiple named sources (e.g. "New Action Movies", "Bad Boys Collection")
        var selectedSourceIdx = -1 // -1 = combined top sources
        val sourcePickerBtn = Button(this).apply {
            id = View.generateViewId()
            text = "List: Combined ▾"
            isAllCaps = false
            setTextColor(ThemeColors.ACCENT)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            visibility = if (folder.sources.size > 1) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiHelpers.dp(context, 10) }
        }
        headerRow.addView(sourcePickerBtn)
        container.addView(headerRow)

        val statusTv = TextView(this).apply {
            text = "Loading ${folder.title}..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        }
        container.addView(statusTv)

        val gridAdapter = PosterGridAdapter(
            onClick = { openDetail(it) },
            onFocus = { meta, view -> focusedCardAction = { showCardContextMenu(RowCard(meta), view) {} } },
            onLongClick = { meta, view -> showCardContextMenu(RowCard(meta), view) {} }
        )
        val grid = TvSafeRecyclerView(this).apply {
            id = View.generateViewId()
            layoutManager = GridLayoutManager(this@MainActivity, 5)
            adapter = gridAdapter
            isSidebarView = ::isInSidebar
            onLeftEdgeTarget = ::leftEdgeToSidebar
            topFocusTarget = { if (sourcePickerBtn.visibility == View.VISIBLE) sourcePickerBtn else backBtn }
            setHasFixedSize(true)
            setItemViewCacheSize(15)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        backBtn.nextFocusDownId = grid.id
        sourcePickerBtn.nextFocusDownId = grid.id
        container.addView(grid)
        contentHost.addView(container)
        currentSectionEntryTarget = { if (gridAdapter.itemCount > 0) grid else backBtn }

        fun loadSelectedSources(focusGridAfter: Boolean) {
            loadJob?.cancel()
            val chosen = if (selectedSourceIdx in folder.sources.indices) {
                listOf(folder.sources[selectedSourceIdx])
            } else {
                folder.sources
            }
            val listTitle = if (selectedSourceIdx in folder.sources.indices) {
                folder.sources[selectedSourceIdx].displayLabel
            } else {
                folder.title
            }
            sourcePickerBtn.text = if (selectedSourceIdx in folder.sources.indices) {
                "List: ${listTitle.take(22)} ▾"
            } else {
                "List: Combined (${folder.sources.size}) ▾"
            }
            statusTv.text = "Loading $listTitle..."

            loadJob = scope.launch {
                val hideUnreleased = TankStorage.getSettings(this@MainActivity).hideUnreleasedOnHome
                val res = CollectionEngine.fetchSources(
                    context = this@MainActivity,
                    sources = chosen,
                    hideUnreleased = hideUnreleased,
                    maxSources = if (selectedSourceIdx >= 0) 1 else 6
                )
                gridAdapter.submit(res.items)
                statusTv.text = when {
                    res.items.isNotEmpty() -> {
                        val note = when {
                            res.missingTmdbKey -> " • Add TMDB API Key on Local Dashboard (http://$serverIp:8765) for more"
                            res.missingTraktKey -> " • Add Trakt Client ID on Local Dashboard for Trakt lists"
                            else -> ""
                        }
                        "${res.items.size} titles in $listTitle$note"
                    }
                    res.missingTmdbKey -> "This folder uses TMDB Discover/Lists. Add a free TMDB API key in Section 7 of Local Dashboard (http://$serverIp:8765)."
                    res.missingTraktKey -> "This folder uses Trakt Lists. Add a Trakt Client ID in Section 7 of Local Dashboard (http://$serverIp:8765)."
                    else -> "No titles returned for $listTitle. Check installed addons or API keys."
                }
                if (focusGridAfter) {
                    if (res.items.isNotEmpty()) grid.requestFocus() else backBtn.requestFocus()
                }
            }
        }

        sourcePickerBtn.setOnClickListener {
            val options = listOf("Combined (Top ${folder.sources.size.coerceAtMost(6)} Lists)") +
                folder.sources.mapIndexed { idx, s -> "${idx + 1}. ${s.displayLabel} [${s.provider.uppercase()}]" }
            val curIdx = if (selectedSourceIdx in folder.sources.indices) selectedSourceIdx + 1 else 0
            UiHelpers.showTvPickerDialog(
                context = this,
                title = "${folder.title} Lists (${folder.sources.size})",
                options = options,
                selectedIndex = curIdx,
                restoreFocusTo = sourcePickerBtn
            ) { picked ->
                selectedSourceIdx = if (picked == 0) -1 else picked - 1
                loadSelectedSources(focusGridAfter = false)
            }
        }

        loadSelectedSources(focusGridAfter = true)
    }

    // =========================================================================
    // STREAMLINED MOVIES / SERIES: Unified Discovery (Catalog Source + Dynamic Genres)
    // =========================================================================

    private data class CatalogSourceOption(
        val label: String,
        val baseUrl: String,
        val requestType: String,
        val catalogId: String,
        val genres: List<String>,
        val genreRequired: Boolean,
        val isCinemeta: Boolean
    )

    private val defaultCinemetaGenres = listOf(
        "Action", "Adventure", "Animation", "Comedy", "Crime",
        "Documentary", "Drama", "Family", "Fantasy", "Horror",
        "Mystery", "Romance", "Sci-Fi", "Thriller", "War"
    )

    private fun buildCatalogSources(type: String): List<CatalogSourceOption> = buildList {
        add(
            CatalogSourceOption(
                label = "Popular / Top Rated (Cinemeta)",
                baseUrl = TankStorage.DEFAULT_CINEMETA.removeSuffix("/manifest.json"),
                requestType = type,
                catalogId = "top",
                genres = defaultCinemetaGenres,
                genreRequired = false,
                isCinemeta = true
            )
        )
        TankStorage.getAddons(this@MainActivity)
            .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA }
            .forEach { addon ->
                addon.catalogs
                    .filter { cat ->
                        cat.type.equals(type, ignoreCase = true) ||
                            (type == "series" && cat.type.equals("anime", ignoreCase = true))
                    }
                    .forEach { cat ->
                        add(
                            CatalogSourceOption(
                                label = "${cat.name} (${addon.name})",
                                baseUrl = addon.baseUrl,
                                requestType = cat.type,
                                catalogId = cat.id,
                                genres = cat.genres,
                                genreRequired = cat.genreRequired,
                                isCinemeta = false
                            )
                        )
                    }
            }
    }

    private fun renderBrowseGrid(type: String, initialGenre: String = "All") {
        contentHost.removeAllViews()
        val sources = buildCatalogSources(type)
        var activeSourceIdx = 0
        var selectedGenre = if (initialGenre.equals("Popular", true)) "All" else initialGenre

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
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
            text = if (type == "movie") "Movies" else "Series"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        fun makeFilterBtn(textVal: String): Button = Button(this).apply {
            text = textVal
            isAllCaps = false
            setTextColor(ThemeColors.ACCENT)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiHelpers.dp(context, 8) }
        }

        val sourceBtn = makeFilterBtn("Catalog: Popular ▾").apply { id = View.generateViewId() }
        val genreBtn = makeFilterBtn("Genre: All ▾").apply { id = View.generateViewId() }
        headerRow.addView(sourceBtn)
        headerRow.addView(genreBtn)
        container.addView(headerRow)

        val statusTv = TextView(this).apply {
            text = "Loading..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 6))
        }
        container.addView(statusTv)

        val loadedItems = mutableListOf<MetaItem>()
        var isLoadingPage = false
        var hasMorePages = true

        val gridAdapter = PosterGridAdapter(
            onClick = { openDetail(it) },
            onFocus = { meta, view -> focusedCardAction = { showCardContextMenu(RowCard(meta), view) {} } },
            onLongClick = { meta, view -> showCardContextMenu(RowCard(meta), view) {} }
        )

        val layoutManager = GridLayoutManager(this, 5)
        val grid = TvSafeRecyclerView(this).apply {
            id = View.generateViewId()
            this.layoutManager = layoutManager
            adapter = gridAdapter
            isSidebarView = ::isInSidebar
            onLeftEdgeTarget = ::leftEdgeToSidebar
            topFocusTarget = { sourceBtn }
            setHasFixedSize(true)
            setItemViewCacheSize(15)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        sourceBtn.nextFocusDownId = grid.id
        genreBtn.nextFocusDownId = grid.id
        container.addView(grid)
        contentHost.addView(container)
        currentSectionEntryTarget = { if (gridAdapter.itemCount > 0) grid else sourceBtn }

        fun availableGenresForCurrentSource(): List<String> {
            val src = sources[activeSourceIdx]
            if (src.genres.isEmpty()) return emptyList()
            return if (src.genreRequired) src.genres else listOf("All") + src.genres
        }

        fun updateFilterLabels() {
            val src = sources[activeSourceIdx]
            val avail = availableGenresForCurrentSource()
            if (avail.isEmpty()) {
                selectedGenre = "All"
                genreBtn.visibility = View.GONE
            } else {
                if (selectedGenre !in avail) selectedGenre = avail.first()
                genreBtn.visibility = View.VISIBLE
                genreBtn.text = "Genre: $selectedGenre ▾"
            }
            sourceBtn.text = "Catalog: ${src.label.take(26)} ▾"
        }

        fun fetchPage(reset: Boolean) {
            if (isLoadingPage && !reset) return
            if (!reset && !hasMorePages) return
            val src = sources[activeSourceIdx]

            if (reset) {
                loadJob?.cancel()
                loadedItems.clear()
                gridAdapter.submit(emptyList())
                hasMorePages = true
                statusTv.text = "Loading ${src.label}${if (selectedGenre != "All") " • $selectedGenre" else ""}..."
            } else {
                statusTv.text = "${loadedItems.size} titles • Loading more..."
            }

            isLoadingPage = true
            val skipOffset = if (reset) 0 else loadedItems.size
            val genreArg = selectedGenre.takeIf { it != "All" && it != "Popular" }

            loadJob = scope.launch {
                val page = AddonEngine.fetchCatalog(
                    type = src.requestType,
                    catalogId = src.catalogId,
                    baseUrl = src.baseUrl,
                    genre = genreArg,
                    skip = skipOffset
                )
                isLoadingPage = false

                val existingIds = loadedItems.mapTo(HashSet()) { it.id }
                val fresh = page.filter { it.id !in existingIds }
                if (fresh.isEmpty()) {
                    hasMorePages = false
                } else {
                    loadedItems.addAll(fresh)
                    gridAdapter.submit(loadedItems.toList())
                    if (page.size < 15) hasMorePages = false
                }

                statusTv.text = if (loadedItems.isEmpty()) {
                    "No titles found for ${src.label}."
                } else {
                    "${loadedItems.size} titles • ${src.label}${if (genreArg != null) " • $genreArg" else ""}"
                }
            }
        }

        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || isLoadingPage || !hasMorePages) return
                val lastVisible = layoutManager.findLastVisibleItemPosition()
                if (loadedItems.isNotEmpty() && lastVisible >= loadedItems.size - 10) {
                    fetchPage(reset = false)
                }
            }
        })

        sourceBtn.setOnClickListener {
            UiHelpers.showTvPickerDialog(
                context = this,
                title = "Select Catalog (${sources.size})",
                options = sources.map { it.label },
                selectedIndex = activeSourceIdx,
                restoreFocusTo = sourceBtn
            ) { picked ->
                activeSourceIdx = picked
                updateFilterLabels()
                fetchPage(reset = true)
            }
        }

        genreBtn.setOnClickListener {
            val avail = availableGenresForCurrentSource()
            if (avail.isEmpty()) return@setOnClickListener
            val curIdx = avail.indexOf(selectedGenre).coerceAtLeast(0)
            UiHelpers.showTvPickerDialog(
                context = this,
                title = "Select Genre (${avail.size})",
                options = avail.map { if (it == "All") "All Genres (Popular)" else it },
                selectedIndex = curIdx,
                restoreFocusTo = genreBtn
            ) { picked ->
                selectedGenre = avail[picked]
                updateFilterLabels()
                fetchPage(reset = true)
            }
        }

        updateFilterLabels()
        fetchPage(reset = true)
    }

    // =========================================================================
    // LIVE TV: TvSafeRecyclerView, Hide 4K Filter, Persistent Group Pill & EPG
    // =========================================================================

    private fun renderLiveTv() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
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
            id = View.generateViewId()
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
            id = View.generateViewId()
            text = "IPTV Setup (QR)"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            setOnClickListener { showLocalPhoneDashboardQrDialog(this) }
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
            id = View.generateViewId()
            text = "Group: All Channels ▾"
            isAllCaps = false
            setTextColor(ThemeColors.ACCENT)
            textSize = 12f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 7)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
        }

        val sortModes = listOf(
            "default" to "Playlist Order",
            "name_asc" to "Name (A → Z)",
            "name_desc" to "Name (Z → A)",
            "fav_first" to "Favorites First",
            "group_asc" to "Group + A → Z"
        )
        fun sortShortLabel(key: String): String = when (key) {
            "name_asc" -> "A–Z"
            "name_desc" -> "Z–A"
            "fav_first" -> "Favs"
            "group_asc" -> "Group"
            else -> "Default"
        }
        val sortBtn = Button(this).apply {
            id = View.generateViewId()
            text = "Sort: ${sortShortLabel(TankStorage.getSettings(this@MainActivity).liveSortMode)} ▾"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 10)
            val v = UiHelpers.dp(context, 7)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
        }

        val filterInput = EditText(this).apply {
            id = View.generateViewId()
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
            id = View.generateViewId()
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
        filterRow.addView(sortBtn)
        filterRow.addView(filterInput)
        filterRow.addView(filterGoBtn)

        val epgStrip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiHelpers.roundedBg(
                context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 8
            )
            val p = UiHelpers.dp(context, 9)
            setPadding(p, UiHelpers.dp(context, 7), p, UiHelpers.dp(context, 7))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 7) }
        }
        val epgNowTv = TextView(this).apply {
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val epgNextTv = TextView(this).apply {
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, UiHelpers.dp(context, 2), 0, UiHelpers.dp(context, 4))
        }
        val epgProgTrack = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#2A2F42"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiHelpers.dp(context, 4)
            )
        }
        val epgProgFill = View(this).apply {
            setBackgroundColor(ThemeColors.ACCENT)
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        epgProgTrack.addView(epgProgFill)
        epgStrip.addView(epgNowTv)
        epgStrip.addView(epgNextTv)
        epgStrip.addView(epgProgTrack)

        var focusedLiveChannel: LiveChannel? = null
        fun updateEpgStrip(ch: LiveChannel?) {
            focusedLiveChannel = ch
            if (ch == null) {
                epgStrip.visibility = View.GONE
                return
            }
            val nn = LiveTvEngine.getNowNext(ch)
            if (nn.now == null && nn.next == null) {
                epgStrip.visibility = View.GONE
                return
            }
            epgStrip.visibility = View.VISIBLE
            val nowProg = nn.now
            epgNowTv.text = if (nowProg != null) {
                "${ch.name}  •  NOW (${nowProg.timeWindow()}): ${nowProg.title}"
            } else {
                "${ch.name}  •  EPG Guide"
            }
            epgNextTv.text = nn.next?.let { "NEXT (${it.timeWindow()}): ${it.title}" } ?: "No upcoming programme listed"
            if (nowProg != null) {
                epgProgTrack.visibility = View.VISIBLE
                val pct = nowProg.progressPercent()
                epgProgTrack.post {
                    val w = epgProgTrack.width
                    if (w > 0) {
                        epgProgFill.layoutParams = FrameLayout.LayoutParams(
                            (w * pct / 100).coerceAtLeast(UiHelpers.dp(this, 4)),
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                }
            } else {
                epgProgTrack.visibility = View.GONE
            }
        }

        val statusTv = TextView(this).apply {
            text = "Loading Live TV channels..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 6))
        }

        var rawLoadedChannels: List<LiveChannel> = emptyList()
        var allChannels: List<LiveChannel> = emptyList()
        var filteredChannels: List<LiveChannel> = emptyList()
        var displayedCount = 0
        var activeGroup = "All Channels"
        var epgStatusSuffix = ""
        var currentFocusedChannelPos = 0
        lateinit var chAdapter: LiveChannelAdapter
        var refreshLiveListFn: (() -> Unit)? = null
        lateinit var scrubberPosTv: TextView

        fun updateScrubberPos(pos: Int) {
            currentFocusedChannelPos = pos.coerceAtLeast(0)
            scrubberPosTv.text = if (filteredChannels.isEmpty()) "0/0" else "${currentFocusedChannelPos + 1}\n/${filteredChannels.size}"
        }

        fun openCreateCustomGroupDialog(restoreFocusTo: View?, onCreated: (String) -> Unit) {
            val dialog = Dialog(this)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.roundedBg(this@MainActivity, ThemeColors.BG_RAIL, ThemeColors.ACCENT, 1, 12)
                val p = UiHelpers.dp(context, 18)
                setPadding(p, p, p, p)
            }
            panel.addView(TextView(this).apply {
                text = "Create Custom Live TV Group"
                setTextColor(ThemeColors.ACCENT)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, 0, UiHelpers.dp(context, 4))
            })
            panel.addView(TextView(this).apply {
                text = "Tip: You can also create & rename groups quickly from your phone at http://$serverIp:8765"
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 11f
                setPadding(0, 0, 0, UiHelpers.dp(context, 10))
            })
            val input = EditText(this).apply {
                hint = "e.g. UK Sports, Movies, News"
                setHintTextColor(ThemeColors.TEXT_SECONDARY)
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13.5f
                setSingleLine(true)
                background = UiHelpers.focusableBg(context)
                val p = UiHelpers.dp(context, 10)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(UiHelpers.dp(context, 360), ViewGroup.LayoutParams.WRAP_CONTENT)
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
                text = "Create"
                isAllCaps = false
                setTextColor(ThemeColors.TEXT_PRIMARY)
                background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
                val h = UiHelpers.dp(context, 14)
                val v = UiHelpers.dp(context, 8)
                setPadding(h, v, h, v)
                setOnClickListener {
                    val name = input.text.toString().trim()
                    if (name.isBlank()) {
                        UiHelpers.showQuickToast(this@MainActivity, "Enter a group name")
                        return@setOnClickListener
                    }
                    if (TankStorage.createCustomLiveGroup(this@MainActivity, name)) {
                        dialog.dismiss()
                        onCreated(name)
                    } else {
                        UiHelpers.showQuickToast(this@MainActivity, "Group \"$name\" already exists")
                    }
                }
            })
            panel.addView(btnRow)
            dialog.setContentView(panel)
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            dialog.setOnDismissListener { restoreFocusTo?.post { restoreFocusTo.requestFocus() } }
            dialog.show()
            input.post { input.requestFocus() }
        }

        fun openAssignChannelToCustomGroupDialog(ch: LiveChannel, anchor: View?) {
            val customGroups = TankStorage.getCustomLiveGroups(this)
            if (customGroups.isEmpty()) {
                openCreateCustomGroupDialog(anchor) { newName ->
                    TankStorage.setChannelCustomGroups(this, ch.channelKey, setOf(newName))
                    UiHelpers.showQuickToast(this, "Added ${ch.name} to 📁 $newName")
                }
                return
            }
            val currentMember = customGroups.filter { ch.channelKey in it.channelKeys }.map { it.name }.toSet()
            UiHelpers.showTvMultiToggleDialog(
                context = this,
                title = "Custom Groups for ${ch.name.take(26)}",
                subtitle = "Check [✓] groups to include this channel",
                items = customGroups.map { it.name to "📁 ${it.name} (${it.channelKeys.size})" },
                initialCheckedKeys = currentMember,
                applyLabel = "Save",
                restoreFocusTo = anchor
            ) { selectedNames ->
                TankStorage.setChannelCustomGroups(this, ch.channelKey, selectedNames)
                UiHelpers.showQuickToast(this, "Updated custom groups for ${ch.name}")
                if (activeGroup.startsWith("📁 ")) refreshLiveListFn?.invoke()
            }
        }

        fun showLiveChannelActions(ch: LiveChannel, adapterPos: Int) {
            val anchor = currentFocus
            val isFav = ch.channelKey in TankStorage.getFavoriteChannels(this)
            val options = listOf(
                if (isFav) "★ Remove from Favorites" else "☆ Add to Favorites",
                "📁 Add / Remove Custom Group...",
                "Hide Channel: ${ch.name.take(30)}",
                "Hide Entire Group: ${ch.group.take(28)}"
            )
            UiHelpers.showTvPickerDialog(this, ch.name, options, 0, anchor) { which ->
                when (which) {
                    0 -> {
                        val starred = TankStorage.toggleFavoriteChannel(this, ch.channelKey)
                        UiHelpers.showQuickToast(this, if (starred) "★ Starred ${ch.name}" else "Removed ${ch.name} from Favorites")
                        chAdapter.updateFavorites(TankStorage.getFavoriteChannels(this), adapterPos)
                    }
                    1 -> openAssignChannelToCustomGroupDialog(ch, anchor)
                    2 -> {
                        TankStorage.toggleHiddenLiveChannel(this, ch.channelKey)
                        UiHelpers.showQuickToast(this, "Hidden channel: ${ch.name}")
                        refreshLiveListFn?.invoke()
                    }
                    3 -> {
                        TankStorage.toggleHiddenLiveGroup(this, ch.group)
                        UiHelpers.showQuickToast(this, "Hidden group: ${ch.group} (unhide in Settings → Live TV)", long = true)
                        if (activeGroup == ch.group) activeGroup = "All Channels"
                        refreshLiveListFn?.invoke()
                    }
                }
            }
        }

        chAdapter = LiveChannelAdapter(
            onClick = { chIndex ->
                val ch = filteredChannels.getOrNull(chIndex) ?: return@LiveChannelAdapter
                val fullIdx = allChannels.indexOfFirst { it === ch }.takeIf { it >= 0 } ?: 0
                launchLiveChannel(ch, allChannels, fullIdx)
            },
            onFocus = { ch, pos ->
                focusedCardAction = { showLiveChannelActions(ch, pos) }
                updateScrubberPos(pos)
                updateEpgStrip(ch)
            },
            onLongClick = { ch, pos -> showLiveChannelActions(ch, pos) }
        )

        val liveLm = FixedLinearLayoutManager(this)
        val recycler = TvSafeRecyclerView(this).apply {
            id = View.generateViewId()
            layoutManager = liveLm
            adapter = chAdapter
            isSidebarView = ::isInSidebar
            onLeftEdgeTarget = ::leftEdgeToSidebar
            topFocusTarget = { groupBtn }
            trapRightEdge = false
            setHasFixedSize(true)
            setItemViewCacheSize(6)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                .apply { rightMargin = UiHelpers.dp(context, 8) }
        }

        fun jumpToChannelPos(targetPos: Int, focusChannelRow: Boolean = false) {
            if (filteredChannels.isEmpty()) return
            val clamped = targetPos.coerceIn(0, filteredChannels.lastIndex)
            if (clamped >= displayedCount) {
                displayedCount = (clamped + 120).coerceAtMost(filteredChannels.size)
                chAdapter.submit(
                    filteredChannels.take(displayedCount),
                    TankStorage.getFavoriteChannels(this)
                )
            }
            liveLm.scrollToPositionWithOffset(clamped, UiHelpers.dp(this, 60))
            updateScrubberPos(clamped)
            if (focusChannelRow) {
                recycler.post {
                    recycler.findViewHolderForAdapterPosition(clamped)?.itemView?.requestFocus()
                }
            }
        }

        liveFastJumpAction = { delta ->
            jumpToChannelPos(currentFocusedChannelPos + delta, focusChannelRow = true)
        }

        // Right-side Fast-Scroll Scrubber Rail (▶ Right to enter • OK to jump • ◀ Left returns to exact channel)
        val scrubberCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiHelpers.roundedBg(context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 8)
            val p = UiHelpers.dp(context, 5)
            setPadding(p, UiHelpers.dp(context, 7), p, UiHelpers.dp(context, 7))
            layoutParams = LinearLayout.LayoutParams(UiHelpers.dp(context, 78), ViewGroup.LayoutParams.MATCH_PARENT)
        }
        scrubberCol.addView(TextView(this).apply {
            text = "FAST JUMP\n(Press OK)"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 8.5f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 3))
        })
        scrubberPosTv = TextView(this).apply {
            text = "0/0"
            setTextColor(ThemeColors.ACCENT)
            textSize = 9.5f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 5))
        }
        fun makeScrubBtn(label: String, onTap: () -> Unit): Button = Button(this).apply {
            id = View.generateViewId()
            text = label
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 10f
            gravity = Gravity.CENTER
            background = UiHelpers.focusableBg(context, radiusDp = 6)
            setPadding(UiHelpers.dp(context, 2), UiHelpers.dp(context, 5), UiHelpers.dp(context, 2), UiHelpers.dp(context, 5))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                .apply { bottomMargin = UiHelpers.dp(context, 5) }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    jumpToChannelPos(currentFocusedChannelPos, focusChannelRow = true)
                    true
                } else false
            }
            setOnClickListener { onTap() }
        }
        val scrubTopBtn = makeScrubBtn("⏮ Top\n(OK)") { jumpToChannelPos(0, focusChannelRow = false) }
        val scrubUpBtn = makeScrubBtn("⏪ -25\n(OK / RW)") { jumpToChannelPos(currentFocusedChannelPos - 25, focusChannelRow = false) }
        val scrubDnBtn = makeScrubBtn("⏩ +25\n(OK / FF)") { jumpToChannelPos(currentFocusedChannelPos + 25, focusChannelRow = false) }
        val scrubEndBtn = makeScrubBtn("⏭ End\n(OK)") { jumpToChannelPos(filteredChannels.lastIndex, focusChannelRow = false) }
        scrubTopBtn.nextFocusUpId = filterGoBtn.id
        scrubberCol.addView(scrubberPosTv)
        scrubberCol.addView(scrubTopBtn)
        scrubberCol.addView(scrubUpBtn)
        scrubberCol.addView(scrubDnBtn)
        scrubberCol.addView(scrubEndBtn)
        scrubberCol.addView(TextView(this).apply {
            text = "◀ Back to List"
            setTextColor(ThemeColors.TEXT_MUTED)
            textSize = 8.5f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 2), 0, 0)
        })

        recycler.nextFocusRightId = scrubDnBtn.id
        groupBtn.nextFocusUpId = refreshBtn.id
        groupBtn.nextFocusDownId = recycler.id
        sortBtn.nextFocusUpId = refreshBtn.id
        sortBtn.nextFocusDownId = recycler.id
        filterInput.nextFocusUpId = refreshBtn.id
        filterInput.nextFocusDownId = recycler.id
        filterGoBtn.nextFocusUpId = setupBtn.id
        filterGoBtn.nextFocusDownId = recycler.id
        refreshBtn.nextFocusDownId = groupBtn.id
        setupBtn.nextFocusDownId = groupBtn.id
        currentSectionEntryTarget = { if (chAdapter.itemCount > 0) recycler else groupBtn }

        val listRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        listRow.addView(recycler)
        listRow.addView(scrubberCol)

        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || displayedCount >= filteredChannels.size) return
                val lastVisible = liveLm.findLastVisibleItemPosition()
                if (lastVisible >= displayedCount - 15) {
                    displayedCount = (displayedCount + 120).coerceAtMost(filteredChannels.size)
                    chAdapter.submit(
                        filteredChannels.take(displayedCount),
                        TankStorage.getFavoriteChannels(this@MainActivity)
                    )
                }
            }
        })

        container.addView(filterRow)
        container.addView(epgStrip)
        container.addView(statusTv)
        container.addView(listRow)
        contentHost.addView(container)

        loadJob = scope.launch {
            val result = LiveTvEngine.loadChannels(this@MainActivity)
            rawLoadedChannels = result.channels

            if (rawLoadedChannels.isEmpty()) {
                statusTv.text = result.errorMessage
                    ?: "No M3U playlist, Xtream Codes login, or Live TV addon configured yet. Tap IPTV Setup (QR) above."
                return@launch
            }

            fun rebuildVisibleChannels() {
                val hiddenQualTags = TankStorage.getSettings(this@MainActivity).hiddenLiveQualityTags
                val hiddenGroups = TankStorage.getHiddenLiveGroups(this@MainActivity)
                val hiddenChs = TankStorage.getHiddenLiveChannels(this@MainActivity)
                allChannels = rawLoadedChannels.filterNot { ch ->
                    MediaClassifier.matchesHiddenLiveQualityTags(ch.name, ch.group, ch.url, hiddenQualTags) ||
                        ch.group in hiddenGroups ||
                        ch.channelKey in hiddenChs
                }
            }

            fun buildGroups(): List<String> {
                val favs = TankStorage.getFavoriteChannels(this@MainActivity)
                val recents = TankStorage.getRecentChannels(this@MainActivity)
                val customGroups = TankStorage.getCustomLiveGroups(this@MainActivity)
                val list = mutableListOf<String>()
                if (favs.isNotEmpty()) list.add("⭐ Favorites")
                if (recents.isNotEmpty()) list.add("🕘 Recent")
                customGroups.forEach { cg -> list.add("📁 ${cg.name}") }
                list.add("All Channels")
                list.addAll(allChannels.map { it.group }.distinct().sorted())
                return list
            }

            fun applyFilters() {
                rebuildVisibleChannels()
                val hiddenTotal = (rawLoadedChannels.size - allChannels.size).coerceAtLeast(0)
                val hiddenTag = if (hiddenTotal > 0) " • $hiddenTotal hidden" else ""
                val favs = TankStorage.getFavoriteChannels(this@MainActivity)
                val recents = TankStorage.getRecentChannels(this@MainActivity)
                val q = filterInput.text.toString().trim()
                val sortMode = TankStorage.getSettings(this@MainActivity).liveSortMode

                val baseList = when {
                    activeGroup == "⭐ Favorites" -> allChannels.filter { it.channelKey in favs }
                    activeGroup == "🕘 Recent" -> {
                        val byKey = allChannels.associateBy { it.channelKey }
                        recents.mapNotNull { byKey[it] }
                    }
                    activeGroup.startsWith("📁 ") -> {
                        val gName = activeGroup.removePrefix("📁 ")
                        val keys = TankStorage.getCustomLiveGroups(this@MainActivity)
                            .firstOrNull { it.name.equals(gName, ignoreCase = true) }
                            ?.channelKeys?.toSet().orEmpty()
                        allChannels.filter { it.channelKey in keys }
                    }
                    activeGroup == "All Channels" -> allChannels
                    else -> allChannels.filter { it.group == activeGroup }
                }
                activeGroup == "All Channels" -> allChannels
                    else -> allChannels.filter { it.group == activeGroup }
                }

                val searched = if (q.isBlank()) baseList else baseList.filter {
                    it.name.contains(q, ignoreCase = true) || it.group.contains(q, ignoreCase = true)
                }

                filteredChannels = when (sortMode) {
                    "name_asc" -> searched.sortedBy { it.name.lowercase() }
                    "name_desc" -> searched.sortedByDescending { it.name.lowercase() }
                    "fav_first" -> searched.sortedWith(
                        compareByDescending<LiveChannel> { it.channelKey in favs }.thenBy { it.name.lowercase() }
                    )
                    "group_asc" -> searched.sortedWith(
                        compareBy<LiveChannel> { it.group.lowercase() }.thenBy { it.name.lowercase() }
                    )
                    else -> searched
                }

                displayedCount = 120.coerceAtMost(filteredChannels.size)
                groupBtn.text = "Group: ${activeGroup.take(22)} ▾"
                sortBtn.text = "Sort: ${sortShortLabel(sortMode)} ▾"
                chAdapter.submit(filteredChannels.take(displayedCount), favs)
                recycler.scrollToPosition(0)
                updateScrubberPos(0)
                statusTv.text = "${filteredChannels.size} of ${allChannels.size} channels$hiddenTag$epgStatusSuffix  •  ⏪/⏩ ±25  •  ▶ Jump Rail  •  ☰ Options"
            }

            refreshLiveListFn = { applyFilters() }

            sortBtn.setOnClickListener {
                val cur = TankStorage.getSettings(this@MainActivity).liveSortMode
                val curIdx = sortModes.indexOfFirst { it.first == cur }.coerceAtLeast(0)
                UiHelpers.showTvPickerDialog(
                    context = this@MainActivity,
                    title = "Sort Live TV Channels",
                    options = sortModes.map { it.second },
                    selectedIndex = curIdx,
                    restoreFocusTo = sortBtn
                ) { picked ->
                    val nextMode = sortModes[picked].first
                    TankStorage.updateSettings(this@MainActivity) { it.copy(liveSortMode = nextMode) }
                    applyFilters()
                }
            }

            fun openManageCustomGroupsDialog() {
                val curGroups = TankStorage.getCustomLiveGroups(this@MainActivity)
                val opts = listOf("+ Create New Custom Group...") +
                    curGroups.map { "📁 ${it.name} (${it.channelKeys.size} ch)" }
                UiHelpers.showTvPickerDialog(
                    context = this@MainActivity,
                    title = "Manage Custom Groups (${curGroups.size})",
                    options = opts,
                    selectedIndex = 0,
                    restoreFocusTo = groupBtn,
                    hintText = "Tip: Press ☰ / hold OK on any channel to add it to a group"
                ) { picked ->
                    if (picked == 0) {
                        openCreateCustomGroupDialog(groupBtn) { newName ->
                            UiHelpers.showQuickToast(this@MainActivity, "Created 📁 $newName — press ☰ on any channel to add it", long = true)
                            activeGroup = "📁 $newName"
                            applyFilters()
                        }
                    } else {
                        val grp = curGroups[picked - 1]
                        val subOpts = listOf(
                            "Open Group: 📁 ${grp.name}",
                            "Delete Custom Group: ${grp.name}"
                        )
                        UiHelpers.showTvPickerDialog(
                            context = this@MainActivity,
                            title = "📁 ${grp.name}",
                            options = subOpts,
                            selectedIndex = 0,
                            restoreFocusTo = groupBtn
                        ) { act ->
                            if (act == 0) {
                                activeGroup = "📁 ${grp.name}"
                                applyFilters()
                            } else {
                                TankStorage.deleteCustomLiveGroup(this@MainActivity, grp.name)
                                if (activeGroup == "📁 ${grp.name}") activeGroup = "All Channels"
                                UiHelpers.showQuickToast(this@MainActivity, "Deleted custom group: ${grp.name}")
                                applyFilters()
                            }
                        }
                    }
                }
            }

            fun openBatchHideGroupsDialog() {
                val allRawGroups = rawLoadedChannels.map { it.group }.distinct().sorted()
                val curHidden = TankStorage.getHiddenLiveGroups(this@MainActivity)
                UiHelpers.showTvMultiToggleDialog(
                    context = this@MainActivity,
                    title = "Hide Multiple Channel Groups (${allRawGroups.size})",
                    subtitle = "Checked [✓] groups will be hidden from Live TV",
                    items = allRawGroups.map { it to it },
                    initialCheckedKeys = curHidden,
                    applyLabel = "Save Hidden",
                    restoreFocusTo = groupBtn
                ) { nextHidden ->
                    val toRemove = curHidden - nextHidden
                    val toAdd = nextHidden - curHidden
                    toRemove.forEach { TankStorage.toggleHiddenLiveGroup(this@MainActivity, it) }
                    toAdd.forEach { TankStorage.toggleHiddenLiveGroup(this@MainActivity, it) }
                    if (activeGroup in nextHidden) activeGroup = "All Channels"
                    UiHelpers.showQuickToast(this@MainActivity, "${nextHidden.size} group(s) hidden")
                    applyFilters()
                }
            }

            groupBtn.setOnClickListener {
                val groups = buildGroups()
                val pickerOptions = listOf(
                    "📁 Create / Manage Custom Groups...",
                    "⚙ Hide / Manage Multiple Groups..."
                ) + groups
                val curIdx = (groups.indexOf(activeGroup).takeIf { it >= 0 }?.plus(2)) ?: 2
                UiHelpers.showTvPickerDialog(
                    context = this@MainActivity,
                    title = "Select Channel Group (${groups.size})",
                    options = pickerOptions,
                    selectedIndex = curIdx,
                    restoreFocusTo = groupBtn,
                    hintText = "☰ / Hold OK = Hide Group",
                    onSecondaryAction = { idx, dismiss ->
                        val grp = pickerOptions.getOrNull(idx) ?: return@showTvPickerDialog
                        if (idx >= 2 && !grp.startsWith("📁 ") && grp != "⭐ Favorites" && grp != "🕘 Recent" && grp != "All Channels") {
                            TankStorage.toggleHiddenLiveGroup(this@MainActivity, grp)
                            if (activeGroup == grp) activeGroup = "All Channels"
                            UiHelpers.showQuickToast(this@MainActivity, "Hidden group: $grp")
                            dismiss()
                            applyFilters()
                        }
                    }
                ) { which ->
                    when (which) {
                        0 -> openManageCustomGroupsDialog()
                        1 -> openBatchHideGroupsDialog()
                        else -> {
                            activeGroup = pickerOptions[which]
                            applyFilters()
                        }
                    }
                }
            }

            filterGoBtn.setOnClickListener {
                hideKeyboard(filterInput)
                applyFilters()
                if (filteredChannels.isNotEmpty()) recycler.requestFocus()
            }
            filterInput.setOnEditorActionListener { v, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    hideKeyboard(v)
                    applyFilters()
                    if (filteredChannels.isNotEmpty()) recycler.requestFocus()
                    true
                } else false
            }

            applyFilters()

            val epgRes = LiveTvEngine.loadEpgIfConfigured(this@MainActivity, allChannels)
            epgStatusSuffix = when {
                epgRes.matchedChannels > 0 -> "  •  EPG: ${epgRes.matchedChannels} ch (${epgRes.sourceLabel})"
                !epgRes.errorMessage.isNullOrBlank() -> "  •  EPG: ${epgRes.errorMessage}"
                else -> ""
            }
            val hiddenTotal = (rawLoadedChannels.size - allChannels.size).coerceAtLeast(0)
            val hiddenTag = if (hiddenTotal > 0) " • $hiddenTotal hidden" else ""
            statusTv.text = "${filteredChannels.size} of ${allChannels.size} channels$hiddenTag$epgStatusSuffix  •  ⏪/⏩ ±25  •  ▶ Jump Rail  •  ☰ Options"
            if (epgRes.matchedChannels > 0) {
                if (chAdapter.itemCount > 0) chAdapter.notifyItemRangeChanged(0, chAdapter.itemCount)
                updateEpgStrip(focusedLiveChannel ?: filteredChannels.firstOrNull())
            }
        }
    }

    private fun launchLiveChannel(ch: LiveChannel, channelList: List<LiveChannel>, index: Int) {
        TankStorage.recordRecentChannel(this, ch.channelKey)

        if (ch.url.startsWith("http", ignoreCase = true)) {
            val singleStream = listOf(
                StreamItem("Live TV", ch.name, ch.url, null, ch.headers, resolution = "LIVE")
            )
            val sessionId = PlaybackSessionStore.put(
                streams = singleStream,
                liveChannels = channelList,
                liveChannelIndex = index
            )
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("sessionId", sessionId)
                    .putExtra("contentId", "livetv_${ch.channelKey.hashCode()}")
                    .putExtra("type", "live")
                    .putExtra("contentName", ch.name)
                    .putExtra("displayTitle", "LIVE  •  ${ch.name}")
                    .putExtra("isLiveTv", true)
                    .putExtra("streamIndex", 0)
            )
            return
        }

        val chId = ch.addonChannelId ?: return
        val chType = ch.addonType ?: "tv"
        UiHelpers.showQuickToast(this, "Loading ${ch.name}...")
        scope.launch {
            val streams = AddonEngine.fetchStreams(this@MainActivity, chType, chId)
                .filter { !it.url.isNullOrBlank() }
            if (streams.isEmpty()) {
                UiHelpers.showQuickToast(this@MainActivity, "No playable live stream returned for ${ch.name}", long = true)
                return@launch
            }
            val sessionId = PlaybackSessionStore.put(
                streams = streams,
                liveChannels = channelList,
                liveChannelIndex = index
            )
            startActivity(
                Intent(this@MainActivity, PlayerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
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
    // VISUAL RELEASE CALENDAR: Scans up to 60 Continue Watching + Library Series
    // =========================================================================

    private data class CalendarEntry(
        val show: MetaItem,
        val episode: EpisodeItem,
        val airTimeMs: Long,
        val badgeText: String,
        val dateText: String,
        val isUpcoming: Boolean
    )

    private data class CalendarSection(
        val title: String,
        val entries: List<CalendarEntry>
    )

    private fun renderCalendar() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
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
            text = "Scanning Continue Watching & Library series for upcoming episodes..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        }
        container.addView(statusTv)

        val sectionAdapter = CalendarSectionsAdapter(::isInSidebar, ::leftEdgeToSidebar) { entry -> openDetail(entry.show) }
        val recycler = TvSafeRecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = sectionAdapter
            isSidebarView = ::isInSidebar
            onLeftEdgeTarget = ::leftEdgeToSidebar
            allowFocusOutTop = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        container.addView(recycler)
        contentHost.addView(container)
        currentSectionEntryTarget = { recycler }

        loadJob = scope.launch {
            // Prioritize Continue Watching first so currently airing shows you're actively watching are always checked
            val cwSeries = TankStorage.getContinueWatching(this@MainActivity)
                .filter { MediaClassifier.isSeriesLike(it.type) }
                .map { it.contentId to it.type }
            val libSeries = TankStorage.getLibrary(this@MainActivity)
                .filter { MediaClassifier.isSeriesLike(it.type) }
                .map { it.id to it.type }

            val seriesTargets = (cwSeries + libSeries).distinctBy { it.first }.take(60)
            if (seriesTargets.isEmpty()) {
                statusTv.text = "Add TV series or anime to your Library (or start watching them) to populate your Release Calendar."
                return@launch
            }

            val isoFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val outFmt = SimpleDateFormat("EEE, dd MMM", Locale.UK)
            val startOfTodayMs = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            val dayMs = 86_400_000L
            val windowStart = startOfTodayMs - (14L * dayMs)
            val windowEnd = startOfTodayMs + (45L * dayMs)

            val entries = mutableListOf<CalendarEntry>()
            var scanned = 0
            for (batch in seriesTargets.chunked(10)) {
                val details = batch.map { (sid, sType) ->
                    async {
                        AddonEngine.fetchMeta(this@MainActivity, sType, sid)
                            ?: if (sType != "series") AddonEngine.fetchMeta(this@MainActivity, "series", sid) else null
                    }
                }.awaitAll().filterNotNull()
                scanned += batch.size

                details.forEach { d ->
                    d.episodes.forEach { ep ->
                        val rawDate = ep.released.take(10)
                        if (rawDate.length == 10) {
                            val parsedMs = runCatching { isoFmt.parse(rawDate)?.time }.getOrNull()
                            if (parsedMs != null && parsedMs in windowStart..windowEnd) {
                                val diffDays = ((parsedMs - startOfTodayMs) / dayMs).toInt()
                                val badge = when {
                                    diffDays == 0 -> "TODAY"
                                    diffDays == 1 -> "TOMORROW"
                                    diffDays > 1 -> "IN ${diffDays}D"
                                    diffDays == -1 -> "YESTERDAY"
                                    else -> "${-diffDays}D AGO"
                                }
                                entries.add(
                                    CalendarEntry(
                                        show = d.meta,
                                        episode = ep,
                                        airTimeMs = parsedMs,
                                        badgeText = badge,
                                        dateText = outFmt.format(parsedMs),
                                        isUpcoming = diffDays >= 0
                                    )
                                )
                            }
                        }
                    }
                }

                val sections = buildList {
                    val today = entries.filter { ((it.airTimeMs - startOfTodayMs) / dayMs).toInt() == 0 }.sortedBy { it.show.name }
                    val thisWeek = entries.filter { ((it.airTimeMs - startOfTodayMs) / dayMs).toInt() in 1..7 }.sortedBy { it.airTimeMs }
                    val later = entries.filter { ((it.airTimeMs - startOfTodayMs) / dayMs).toInt() > 7 }.sortedBy { it.airTimeMs }
                    val recent = entries.filter { ((it.airTimeMs - startOfTodayMs) / dayMs).toInt() < 0 }.sortedByDescending { it.airTimeMs }

                    if (today.isNotEmpty()) add(CalendarSection("Airing Today (${today.size})", today))
                    if (thisWeek.isNotEmpty()) add(CalendarSection("This Week (${thisWeek.size})", thisWeek))
                    if (later.isNotEmpty()) add(CalendarSection("Coming Soon (${later.size})", later))
                    if (recent.isNotEmpty()) add(CalendarSection("Recently Aired (${recent.size})", recent))
                }
                sectionAdapter.submit(sections)
                statusTv.text = if (scanned < seriesTargets.size) {
                    "Scanning $scanned/${seriesTargets.size} tracked shows • ${entries.size} episodes found..."
                } else if (entries.isEmpty()) {
                    "No upcoming or recent episodes (-14 / +45 days) across your ${seriesTargets.size} tracked shows."
                } else {
                    "${entries.size} episodes across ${seriesTargets.size} tracked series"
                }
            }
        }
    }

    // =========================================================================
    // YOUTUBE: Focus-Prefetched Ad-Free YouTube Hub + Instant Thumbnail Launch
    // =========================================================================

    private fun renderYouTube(initialSearch: String? = null) {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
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

        val ytSession = TankStorage.getYouTubeAuthSession(this)
        val ytAccountBtn = Button(this).apply {
            id = View.generateViewId()
            text = if (ytSession != null) "✓ YouTube Account ▾" else "Sign In YouTube (QR)"
            isAllCaps = false
            setTextColor(if (ytSession != null) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
            textSize = 12f
            background = UiHelpers.focusableBg(
                context,
                normalColor = if (ytSession != null) ThemeColors.BG_SURFACE else ThemeColors.ACCENT_DIM
            )
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
            setOnClickListener {
                if (ytSession != null) {
                    UiHelpers.showTvPickerDialog(
                        this@MainActivity,
                        "YouTube Account",
                        listOf("Re-link with QR Code", "Sign Out of YouTube"),
                        0,
                        this
                    ) { idx ->
                        if (idx == 0) showYouTubeQrLoginDialog(this)
                        else {
                            TankStorage.saveYouTubeAuthSession(this@MainActivity, null)
                            UiHelpers.showQuickToast(this@MainActivity, "Signed out of YouTube")
                            renderYouTube()
                        }
                    }
                } else {
                    showYouTubeQrLoginDialog(this)
                }
            }
        }
        headerRow.addView(ytAccountBtn)
        container.addView(headerRow)

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }

        val searchInput = EditText(this).apply {
            id = View.generateViewId()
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
            id = View.generateViewId()
            text = "Search"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12.5f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 14)
            val v = UiHelpers.dp(context, 9)
            setPadding(h, v, h, v)
        }
        searchInput.nextFocusUpId = ytAccountBtn.id
        searchGoBtn.nextFocusUpId = ytAccountBtn.id
        ytAccountBtn.nextFocusDownId = searchInput.id
        searchRow.addView(searchInput)
        searchRow.addView(searchGoBtn)
        container.addView(searchRow)

        val categories = buildList {
            if (ytSession != null) {
                add("Home" to "__YT_FEED:FEwhat_to_watch")
                add("Subscriptions" to "__YT_FEED:FEsubscriptions")
                add("Watch Later" to "__YT_FEED:VLWL")
                add("YT History" to "__YT_FEED:FEhistory")
            }
            add("Trending" to "Trending")
            add("Local Recent" to "__RECENT__")
            add("Trailers" to "official movie trailers 2026")
            add("Tech" to "tech reviews")
            add("Gaming" to "gaming highlights")
            add("Music" to "official music videos")
            add("News" to "world news today")
        }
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

        val catButtons = mutableListOf<Pair<String, Button>>()
        var activeCatBtn: Button? = null

        val ytAdapter = YouTubeGridAdapter(
            onFocus = { video -> YouTubeStreamPrefetcher.onVideoFocused(this, video.videoId) },
            onClick = { video -> playYouTubeVideo(video) }
        )
        val ytGrid = TvSafeRecyclerView(this).apply {
            id = View.generateViewId()
            layoutManager = GridLayoutManager(this@MainActivity, 3)
            adapter = ytAdapter
            isSidebarView = ::isInSidebar
            onLeftEdgeTarget = ::leftEdgeToSidebar
            topFocusTarget = { activeCatBtn ?: catButtons.firstOrNull()?.second ?: searchInput }
            setItemViewCacheSize(12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        container.addView(ytGrid)
        contentHost.addView(container)
        currentSectionEntryTarget = { activeCatBtn ?: catButtons.firstOrNull()?.second ?: ytGrid }

        fun loadYouTube(label: String, query: String) {
            catButtons.forEach { (catLabel, btn) ->
                val isSel = catLabel == label
                if (isSel) activeCatBtn = btn
                btn.setTextColor(if (isSel) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
                btn.background = UiHelpers.focusableBg(
                    this,
                    normalColor = if (isSel) ThemeColors.ACCENT_DIM else ThemeColors.BG_SURFACE
                )
            }
            val downTargetId = (activeCatBtn ?: catButtons.firstOrNull()?.second)?.id ?: ytGrid.id
            searchInput.nextFocusDownId = downTargetId
            searchGoBtn.nextFocusDownId = downTargetId
            loadJob?.cancel()
            YouTubeStreamPrefetcher.cancelPendingFocus()
            if (query == "__RECENT__") {
                val history = TankStorage.getYouTubeHistory(this)
                ytAdapter.submit(history)
                statusTv.text = if (history.isEmpty()) {
                    "No recently watched YouTube videos yet."
                } else {
                    "${history.size} recently watched videos"
                }
                return
            }

            statusTv.text = "Loading $label..."
            loadJob = scope.launch {
                val (videos, err) = if (query.startsWith("__YT_FEED:")) {
                    YouTubeAuthEngine.fetchBrowseFeed(this@MainActivity, query.removePrefix("__YT_FEED:"))
                } else {
                    YouTubeEngine.fetchCategoryOrSearch(query)
                }
                ytAdapter.submit(videos)
                statusTv.text = when {
                    videos.isNotEmpty() -> "${videos.size} videos ($label) • Focus-prefetch + SponsorBlock + 0–200% Vol"
                    !err.isNullOrBlank() -> err
                    else -> "No videos found for $label."
                }
            }
        }

        categories.forEach { (label, query) ->
            val btn = Button(this).apply {
                id = View.generateViewId()
                text = label
                isAllCaps = false
                textSize = 11.5f
                isFocusable = true
                nextFocusUpId = searchInput.id
                nextFocusDownId = ytGrid.id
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

        if (!initialSearch.isNullOrBlank()) {
            searchInput.setText(initialSearch)
            loadYouTube("\"$initialSearch\"", initialSearch)
            ytGrid.requestFocus()
        } else if (ytSession != null) {
            loadYouTube("Subscriptions", "__YT_FEED:FEsubscriptions")
        } else {
            loadYouTube("Trending", "Trending")
        }
    }

    private fun playYouTubeVideo(video: YouTubeVideoItem) {
        TankStorage.recordYouTubeHistory(this, video)
        YouTubeStreamPrefetcher.cancelPendingFocus(exceptVideoId = video.videoId)

        // Cache hit -> launch straight into PlayerActivity with 0 extraction wait
        val cached = YouTubeStreamPrefetcher.peekFresh(video.videoId)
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
                    .putExtra("contentName", cached.title)
                    .putExtra("displayTitle", cached.title)
                    .putExtra("isLiveTv", cached.isLive)
                    .putExtra("streamIndex", 0)
            )
            return
        }

        // Cache miss or in-flight prefetch -> open PlayerActivity immediately with thumbnail backdrop
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("contentId", "yt_${video.videoId}")
                .putExtra("type", "youtube")
                .putExtra("contentName", video.title)
                .putExtra("displayTitle", video.title)
                .putExtra("pendingYoutubeVideoId", video.videoId)
                .putExtra("pendingYoutubeThumb", video.thumbnailUrl ?: "https://i.ytimg.com/vi/${video.videoId}/hqdefault.jpg")
        )
    }

    // =========================================================================
    // SEARCH: Combined Movies + Series Search + Recent Search History Chips
    // =========================================================================

    private fun renderSearch(initialQuery: String? = null) {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        container.addView(TextView(this).apply {
            text = "Search Movies & Series"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        })

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }

        val input = EditText(this).apply {
            id = View.generateViewId()
            hint = "Type title (or search from Phone Remote /remote)..."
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

        val historyScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }
        val historyRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        historyScroll.addView(historyRow)

        val statusTv = TextView(this).apply {
            text = "Enter a title and press Search."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        }

        val gridAdapter = PosterGridAdapter(
            onClick = { openDetail(it) },
            onFocus = { meta, view -> focusedCardAction = { showCardContextMenu(RowCard(meta), view) {} } },
            onLongClick = { meta, view -> showCardContextMenu(RowCard(meta), view) {} }
        )
        val grid = TvSafeRecyclerView(this).apply {
            id = View.generateViewId()
            layoutManager = GridLayoutManager(this@MainActivity, 5)
            adapter = gridAdapter
            isSidebarView = ::isInSidebar
            onLeftEdgeTarget = ::leftEdgeToSidebar
            topFocusTarget = {
                if (historyScroll.visibility == View.VISIBLE && historyRow.childCount > 0) {
                    historyRow.getChildAt(0)
                } else input
            }
            setItemViewCacheSize(15)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        currentSectionEntryTarget = { input }

        lateinit var runSearchFn: (String) -> Unit

        fun renderHistoryChips() {
            historyRow.removeAllViews()
            val hist = TankStorage.getSearchHistory(this)
            if (hist.isEmpty()) {
                historyScroll.visibility = View.GONE
                return
            }
            historyScroll.visibility = View.VISIBLE
            hist.forEach { q ->
                historyRow.addView(Button(this).apply {
                    text = "🕘 $q"
                    isAllCaps = false
                    setTextColor(ThemeColors.TEXT_PRIMARY)
                    textSize = 11f
                    background = UiHelpers.focusableBg(context, radiusDp = 6)
                    val h = UiHelpers.dp(context, 10)
                    val v = UiHelpers.dp(context, 4)
                    setPadding(h, v, h, v)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = UiHelpers.dp(context, 6) }
                    setOnClickListener {
                        input.setText(q)
                        runSearchFn(q)
                    }
                })
            }
            historyRow.addView(Button(this).apply {
                text = "Clear"
                isAllCaps = false
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 11f
                background = UiHelpers.focusableBg(context, normalColor = ThemeColors.BG_RAIL, radiusDp = 6)
                val h = UiHelpers.dp(context, 10)
                val v = UiHelpers.dp(context, 4)
                setPadding(h, v, h, v)
                setOnClickListener {
                    TankStorage.clearSearchHistory(this@MainActivity)
                    renderHistoryChips()
                }
            })
        }

        runSearchFn = { rawQuery ->
            val q = rawQuery.trim()
            if (q.isNotEmpty()) {
                hideKeyboard(input)
                TankStorage.recordSearchQuery(this, q)
                renderHistoryChips()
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
        }

        val goBtn = Button(this).apply {
            text = "Search"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 18)
            val v = UiHelpers.dp(context, 10)
            setPadding(h, v, h, v)
            setOnClickListener { runSearchFn(input.text.toString()) }
        }

        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                runSearchFn(input.text.toString())
                true
            } else false
        }

        searchRow.addView(input)
        searchRow.addView(goBtn)

        container.addView(searchRow)
        container.addView(historyScroll)
        container.addView(statusTv)
        container.addView(grid)
        contentHost.addView(container)

        renderHistoryChips()
        if (!initialQuery.isNullOrBlank()) {
            input.setText(initialQuery)
            runSearchFn(initialQuery)
        }
    }

    // =========================================================================
    // LIBRARY: Full Paginated Library + All / Movies / Series + Grid/List
    // =========================================================================

    private var libraryFilterType: String = "all"
    private var libraryListMode: Boolean = false

    private fun renderLibrary() {
        contentHost.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        val allLib = TankStorage.getLibrary(this)
        val movieCount = allLib.count { it.type == "movie" }
        val seriesCount = allLib.count { MediaClassifier.isSeriesLike(it.type) }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
        }
        headerRow.addView(TextView(this).apply {
            text = "My Library (${allLib.size})"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        val viewToggleBtn = Button(this).apply {
            id = View.generateViewId()
            text = if (libraryListMode) "View: List ▾" else "View: Grid ▾"
            isAllCaps = false
            setTextColor(ThemeColors.ACCENT)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 5)
            setPadding(h, v, h, v)
            setOnClickListener {
                libraryListMode = !libraryListMode
                renderLibrary()
            }
        }
        headerRow.addView(viewToggleBtn)
        container.addView(headerRow)

        if (allLib.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "Your library is empty.\nOpen any movie or series and select \"+ Library\" (or sign into Nuvio Cloud under Settings → Accounts, QR & Addons)."
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 14f
                setPadding(0, UiHelpers.dp(context, 24), 0, 0)
            })
            contentHost.addView(container)
            currentSectionEntryTarget = { viewToggleBtn }
            return
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 10) }
        }

        val tabs = listOf(
            "all" to "All (${allLib.size})",
            "movie" to "Movies ($movieCount)",
            "series" to "Series ($seriesCount)"
        )
        val tabBtns = mutableListOf<Pair<String, Button>>()
        var activeTabBtn: Button? = null

        val filterInput = EditText(this).apply {
            id = View.generateViewId()
            hint = "Filter library..."
            setHintTextColor(ThemeColors.TEXT_SECONDARY)
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 13f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = UiHelpers.focusableBg(context)
            nextFocusUpId = viewToggleBtn.id
            val p = UiHelpers.dp(context, 8)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = UiHelpers.dp(context, 8) }
        }

        val recycler = TvSafeRecyclerView(this).apply {
            id = View.generateViewId()
            layoutManager = if (libraryListMode) LinearLayoutManager(this@MainActivity) else GridLayoutManager(this@MainActivity, 5)
            isSidebarView = ::isInSidebar
            onLeftEdgeTarget = ::leftEdgeToSidebar
            topFocusTarget = { activeTabBtn ?: tabBtns.firstOrNull()?.second ?: viewToggleBtn }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        filterInput.nextFocusDownId = recycler.id

        val gridAdapter = PosterGridAdapter(
            onClick = { openDetail(it) },
            onFocus = { meta, view -> focusedCardAction = { showCardContextMenu(RowCard(meta), view) { renderLibrary() } } },
            onLongClick = { meta, view -> showCardContextMenu(RowCard(meta), view) { renderLibrary() } }
        )
        val listAdapter = LibraryListAdapter(
            onClick = { openDetail(it) },
            onFocus = { meta, view -> focusedCardAction = { showCardContextMenu(RowCard(meta), view) { renderLibrary() } } },
            onLongClick = { meta, view -> showCardContextMenu(RowCard(meta), view) { renderLibrary() } }
        )
        recycler.adapter = if (libraryListMode) listAdapter else gridAdapter

        fun applyLibFilter() {
            tabBtns.forEach { (key, b) ->
                val sel = key == libraryFilterType
                if (sel) activeTabBtn = b
                b.setTextColor(if (sel) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
                b.background = UiHelpers.focusableBg(
                    this,
                    normalColor = if (sel) ThemeColors.ACCENT_DIM else ThemeColors.BG_SURFACE
                )
            }
            viewToggleBtn.nextFocusDownId = (activeTabBtn ?: tabBtns.firstOrNull()?.second)?.id ?: recycler.id
            val q = filterInput.text.toString().trim()
            val filtered = allLib
                .filter {
                    libraryFilterType == "all" ||
                        (libraryFilterType == "series" && MediaClassifier.isSeriesLike(it.type)) ||
                        it.type == libraryFilterType
                }
                .filter { q.isBlank() || it.name.contains(q, ignoreCase = true) }
                .map { MetaItem(it.id, it.type, it.name, it.poster, releaseInfo = it.releaseInfo) }

            if (libraryListMode) listAdapter.submit(filtered) else gridAdapter.submit(filtered)
        }

        tabs.forEach { (key, label) ->
            val btn = Button(this).apply {
                id = View.generateViewId()
                text = label
                isAllCaps = false
                textSize = 11.5f
                isFocusable = true
                nextFocusUpId = viewToggleBtn.id
                nextFocusDownId = recycler.id
                val h = UiHelpers.dp(context, 11)
                val v = UiHelpers.dp(context, 6)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(context, 6) }
                setOnClickListener {
                    libraryFilterType = key
                    applyLibFilter()
                }
            }
            tabBtns.add(key to btn)
            bar.addView(btn)
        }
        bar.addView(filterInput)

        filterInput.setOnEditorActionListener { v, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                hideKeyboard(v)
                applyLibFilter()
                recycler.requestFocus()
                true
            } else false
        }

        container.addView(bar)
        container.addView(recycler)
        contentHost.addView(container)
        currentSectionEntryTarget = { activeTabBtn ?: tabBtns.firstOrNull()?.second ?: viewToggleBtn }
        applyLibFilter()
    }

    // =========================================================================
    // CATEGORIZED SETTINGS HUB & SUB-PAGES (Decluttered v0.8.2 Architecture)
    // =========================================================================

    private fun renderSettingsRouter() {
        when (activeSettingsPage) {
            SettingsPage.HUB -> renderSettingsHub()
            SettingsPage.HOME_LAYOUT -> renderSettingsHomeLayout()
            SettingsPage.COLLECTIONS -> {
                val editId = editingCollectionId
                if (!editId.isNullOrBlank()) renderSettingsCollectionFolders(editId)
                else renderSettingsCollections()
            }
            SettingsPage.PLAYBACK -> renderSettingsPlayback()
            SettingsPage.LIVE_TV -> renderSettingsLiveTv()
            SettingsPage.ACCOUNTS -> renderSettingsAccountsAndAddons()
            SettingsPage.SYSTEM -> renderSettingsSystem()
        }
    }

    private fun createSettingsPageContainer(
        page: SettingsPage,
        showBack: Boolean = true
    ): Pair<ScrollView, LinearLayout> {
        contentHost.removeAllViews()
        val scroll = ScrollView(this).apply {
            val pad = UiHelpers.dp(context, 20)
            setPadding(pad, UiHelpers.dp(context, 16), pad, pad)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 12) }
        }
        if (showBack) {
            headerRow.addView(Button(this).apply {
                text = "← Settings"
                isAllCaps = false
                setTextColor(ThemeColors.ACCENT)
                textSize = 12f
                background = UiHelpers.focusableBg(context)
                val h = UiHelpers.dp(context, 12)
                val v = UiHelpers.dp(context, 6)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(context, 12) }
                setOnClickListener { openSettingsPage(SettingsPage.HUB) }
            })
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = page.title
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = page.subtitle
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
        })
        headerRow.addView(titleCol)
        col.addView(headerRow)

        scroll.addView(col)
        contentHost.addView(scroll)
        return scroll to col
    }

    private fun addCategoryHeader(parent: LinearLayout, label: String) {
        parent.addView(TextView(this).apply {
            text = label
            setTextColor(ThemeColors.ACCENT)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(UiHelpers.dp(context, 2), UiHelpers.dp(context, 10), 0, UiHelpers.dp(context, 6))
        })
    }

    private fun addSettingRow(
        parent: LinearLayout,
        title: String,
        subtitle: String,
        valueProvider: () -> String,
        onRegisterRefresh: ((() -> Unit) -> Unit)? = null,
        onClick: (rowView: View, refreshValue: () -> Unit) -> Unit
    ): View {
        val valTv = TextView(this).apply {
            text = valueProvider()
            setTextColor(ThemeColors.ACCENT)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        }
        val refreshValue = { valTv.text = valueProvider() }
        onRegisterRefresh?.invoke(refreshValue)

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
            ).apply { bottomMargin = UiHelpers.dp(context, 7) }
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
        parent.addView(row)
        return row
    }

    private fun renderSettingsHub() {
        val (_, col) = createSettingsPageContainer(SettingsPage.HUB, showBack = false)
        val s = TankStorage.getSettings(this)
        val acc = TankStorage.getAccountSession(this)
        val cols = TankStorage.getCollections(this)
        val addons = TankStorage.getAddons(this)
        val hiddenGroups = TankStorage.getHiddenLiveGroups(this)
        val hiddenChs = TankStorage.getHiddenLiveChannels(this)

        val homeModeBadge = when {
            !s.showCinemetaOnHome && !s.showAddonCatalogsOnHome && s.showCollectionsOnHome -> "Collections Only  ▸"
            s.showCollectionsOnHome && (s.showCinemetaOnHome || s.showAddonCatalogsOnHome) -> "Collections + Catalogs  ▸"
            else -> "Customize  ▸"
        }
        val liveBadge = buildList {
            if (s.hiddenLiveQualityTags.isNotEmpty()) add("${s.hiddenLiveQualityTags.joinToString("/")} Off")
            val customHidden = hiddenGroups.size + hiddenChs.size
            if (customHidden > 0) add("$customHidden Hidden")
        }.joinToString(" • ").ifBlank { "All Channels" } + "  ▸"

        val hubRows = LinkedHashMap<SettingsPage, View>()

        hubRows[SettingsPage.HOME_LAYOUT] = addSettingRow(
            col,
            "Home Layout",
            "Hero banner, Collections Only mode, Cinemeta, hide unreleased & addon catalogs",
            { homeModeBadge }
        ) { _, _ -> openSettingsPage(SettingsPage.HOME_LAYOUT) }

        hubRows[SettingsPage.COLLECTIONS] = addSettingRow(
            col,
            "Collections",
            "Pin, reorder, hide/show Collections & manage folders on Home",
            { "${cols.count { it.enabled }} / ${cols.size} visible  ▸" }
        ) { _, _ -> openSettingsPage(SettingsPage.COLLECTIONS) }

        hubRows[SettingsPage.PLAYBACK] = addSettingRow(
            col,
            "Playback, Audio & Subtitles",
            "Movies/TV audio (${s.preferredAudioLang.uppercase()}) • Anime (${AnimeAudioMode.fromKey(s.preferredAnimeAudioLang).label}) • Subtitles & Skip",
            { "Configure  ▸" }
        ) { _, _ -> openSettingsPage(SettingsPage.PLAYBACK) }

        hubRows[SettingsPage.LIVE_TV] = addSettingRow(
            col,
            "Live TV (IPTV)",
            "Sidebar toggle, Hide 4K/8K channels, manage hidden groups/channels & EPG cache",
            { liveBadge }
        ) { _, _ -> openSettingsPage(SettingsPage.LIVE_TV) }

        hubRows[SettingsPage.ACCOUNTS] = addSettingRow(
            col,
            "Accounts, QR & Addons",
            if (acc != null) "Signed in: ${acc.email} • ${addons.size} addons • Local Phone Dashboard"
            else "Sign in via 1-Tap nuvio.tv QR • Local Phone Dashboard (http://$serverIp:8765)",
            { "${addons.size} addons  ▸" }
        ) { _, _ -> openSettingsPage(SettingsPage.ACCOUNTS) }

        hubRows[SettingsPage.SYSTEM] = addSettingRow(
            col,
            "Appearance, Network & System",
            "Accent color (${ThemeColors.accentLabel(s.accentColor)}), Sidebar (${if (s.autoCollapseSidebar) "Icons" else "Full"}), DoH (${s.dohProvider})",
            { "v0.8.4  ▸" }
        ) { _, _ -> openSettingsPage(SettingsPage.SYSTEM) }

        val targetFocus = hubRows[lastSettingsHubFocusPage] ?: hubRows.values.firstOrNull()
        currentSectionEntryTarget = { hubRows[lastSettingsHubFocusPage] ?: hubRows.values.firstOrNull() }
        targetFocus?.post { targetFocus.requestFocus() }
    }

    private fun renderSettingsHomeLayout(restoreScrollY: Int = 0, restoreFocusKey: String? = null) {
        val (scroll, col) = createSettingsPageContainer(SettingsPage.HOME_LAYOUT)
        val focusTargets = HashMap<String, View>()

        addCategoryHeader(col, "QUICK PRESET")

        val presetRow = addSettingRow(
            col,
            "Collections Only Mode (Hide Cinemeta + All Addon Catalogs)",
            "One-click Desktop Nuvio / Kaptain Home layout: shows Hero, Continue Watching & Collections only (Cinemeta stays active in background for metadata)",
            {
                val cur = TankStorage.getSettings(this)
                if (!cur.showCinemetaOnHome && !cur.showAddonCatalogsOnHome && cur.showCollectionsOnHome) "Active" else "Apply"
            }
        ) { _, _ ->
            val sy = scroll.scrollY
            TankStorage.updateSettings(this) {
                it.copy(
                    showCollectionsOnHome = true,
                    showCinemetaOnHome = false,
                    showAddonCatalogsOnHome = false
                )
            }
            cachedHomeCatalogRows = emptyList()
            UiHelpers.showQuickToast(this, "Home set to Collections Only (Cinemeta & raw addon rows hidden)")
            renderSettingsHomeLayout(restoreScrollY = sy, restoreFocusKey = "hl_preset")
        }
        focusTargets["hl_preset"] = presetRow

        addCategoryHeader(col, "HOME SECTIONS")

        addSettingRow(
            col,
            "Show Hero Banner",
            "Compact poster + synopsis header at the top of Home",
            { if (TankStorage.getSettings(this).showHeroOnHome) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(showHeroOnHome = !it.showHeroOnHome) }
            refresh()
        }

        addSettingRow(
            col,
            "Show Continue Watching Row",
            "Displays local & Nuvio Cloud resume progress at the top of Home",
            { if (TankStorage.getSettings(this).showContinueWatchingOnHome) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(showContinueWatchingOnHome = !it.showContinueWatchingOnHome) }
            refresh()
        }

        addSettingRow(
            col,
            "Show Collections on Home",
            "Displays enabled Nuvio Collections folder rows on Home",
            { if (TankStorage.getSettings(this).showCollectionsOnHome) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(showCollectionsOnHome = !it.showCollectionsOnHome) }
            refresh()
        }

        addSettingRow(
            col,
            "Hide Unreleased Content",
            "Hides movies and series with future release dates from Home rows",
            { if (TankStorage.getSettings(this).hideUnreleasedOnHome) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(hideUnreleasedOnHome = !it.hideUnreleasedOnHome) }
            cachedHomeCatalogRows = emptyList()
            refresh()
        }

        addCategoryHeader(col, "CINEMETA CATALOGS (SAFE TO HIDE — METADATA FALLBACK STAYS ACTIVE)")

        val cinemetaRow = addSettingRow(
            col,
            "Show Cinemeta Rows on Home",
            "Master switch for Cinemeta Popular Movies / Series rows on Home",
            { if (TankStorage.getSettings(this).showCinemetaOnHome) "ON" else "OFF" }
        ) { _, _ ->
            val sy = scroll.scrollY
            TankStorage.updateSettings(this) { it.copy(showCinemetaOnHome = !it.showCinemetaOnHome) }
            cachedHomeCatalogRows = emptyList()
            renderSettingsHomeLayout(restoreScrollY = sy, restoreFocusKey = "hl_cinemeta")
        }
        focusTargets["hl_cinemeta"] = cinemetaRow

        if (TankStorage.getSettings(this).showCinemetaOnHome) {
            addSettingRow(
                col,
                "Cinemeta — Popular Movies",
                "Shows Cinemeta Popular Movies row on Home",
                { if (TankStorage.getSettings(this).showPopularMoviesOnHome) "ON" else "OFF" }
            ) { _, refresh ->
                TankStorage.updateSettings(this) { it.copy(showPopularMoviesOnHome = !it.showPopularMoviesOnHome) }
                cachedHomeCatalogRows = emptyList()
                refresh()
            }

            addSettingRow(
                col,
                "Cinemeta — Popular Series",
                "Shows Cinemeta Popular Series row on Home",
                { if (TankStorage.getSettings(this).showPopularSeriesOnHome) "ON" else "OFF" }
            ) { _, refresh ->
                TankStorage.updateSettings(this) { it.copy(showPopularSeriesOnHome = !it.showPopularSeriesOnHome) }
                cachedHomeCatalogRows = emptyList()
                refresh()
            }
        }

        addCategoryHeader(col, "CUSTOM ADDON CATALOGS (BELOW COLLECTIONS)")

        val masterAddonRow = addSettingRow(
            col,
            "Show Custom Addon Catalogs on Home (Master Switch)",
            "Turn OFF to hide all raw addon rows on Home at once. Turn ON to choose individual addon rows below.",
            { if (TankStorage.getSettings(this).showAddonCatalogsOnHome) "ON" else "OFF" }
        ) { _, _ ->
            val sy = scroll.scrollY
            TankStorage.updateSettings(this) { it.copy(showAddonCatalogsOnHome = !it.showAddonCatalogsOnHome) }
            cachedHomeCatalogRows = emptyList()
            renderSettingsHomeLayout(restoreScrollY = sy, restoreFocusKey = "hl_addon_master")
        }
        focusTargets["hl_addon_master"] = masterAddonRow

        if (TankStorage.getSettings(this).showAddonCatalogsOnHome) {
            val allAddonCats = TankStorage.getAddons(this)
                .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA }
                .flatMap { addon ->
                    addon.catalogs
                        .filter { it.type == "movie" || it.type == "series" || it.type == "anime" }
                        .map { addon to it }
                }

            if (allAddonCats.isEmpty()) {
                col.addView(TextView(this).apply {
                    text = "No custom addon catalogs found yet. Sync your Nuvio account or install AIOMetadata / AIOStreams under Accounts, QR & Addons."
                    setTextColor(ThemeColors.TEXT_SECONDARY)
                    textSize = 12f
                    setPadding(UiHelpers.dp(context, 4), UiHelpers.dp(context, 6), 0, 0)
                })
            } else {
                val catRefreshers = mutableListOf<() -> Unit>()

                addSettingRow(
                    col,
                    "Hide All Individual Addon Rows",
                    "Marks all ${allAddonCats.size} rows below as Hidden while keeping the Master Switch ON so you can enable just 1 or 2",
                    { "Hide All" }
                ) { _, _ ->
                    val allKeys = allAddonCats.map { (a, c) -> TankStorage.catalogKey(a.manifestUrl, c.type, c.id) }.toSet()
                    TankStorage.updateSettings(this) { it.copy(hiddenHomeCatalogKeys = allKeys) }
                    cachedHomeCatalogRows = emptyList()
                    catRefreshers.forEach { it() }
                    UiHelpers.showQuickToast(this, "Marked all individual addon catalogs as Hidden")
                }

                addSettingRow(
                    col,
                    "Reset Individual Addon Rows to Visible",
                    "Re-enables all ${allAddonCats.size} individual addon rows below",
                    { "Show All" }
                ) { _, _ ->
                    TankStorage.updateSettings(this) { it.copy(hiddenHomeCatalogKeys = emptySet()) }
                    cachedHomeCatalogRows = emptyList()
                    catRefreshers.forEach { it() }
                    UiHelpers.showQuickToast(this, "All individual addon catalogs set to Visible")
                }

                allAddonCats.forEach { (addon, cat) ->
                    val key = TankStorage.catalogKey(addon.manifestUrl, cat.type, cat.id)
                    addSettingRow(
                        col,
                        "${cat.name} (${cat.type.replaceFirstChar { it.uppercase() }})",
                        addon.name,
                        { if (key in TankStorage.getSettings(this).hiddenHomeCatalogKeys) "Hidden" else "Visible" },
                        onRegisterRefresh = { r -> catRefreshers.add(r) }
                    ) { _, refresh ->
                        TankStorage.updateSettings(this) { cur ->
                            val nextSet = cur.hiddenHomeCatalogKeys.toMutableSet()
                            if (key in nextSet) nextSet.remove(key) else nextSet.add(key)
                            cur.copy(hiddenHomeCatalogKeys = nextSet)
                        }
                        cachedHomeCatalogRows = emptyList()
                        refresh()
                    }
                }
            }
        }

        currentSectionEntryTarget = { presetRow }
        if (restoreScrollY > 0 || restoreFocusKey != null) {
            scroll.post {
                scroll.scrollTo(0, restoreScrollY)
                restoreFocusKey?.let { focusTargets[it]?.requestFocus() }
            }
        } else {
            presetRow.post { presetRow.requestFocus() }
        }
    }

    private fun renderSettingsCollections(restoreScrollY: Int = 0, restoreFocusKey: String? = null) {
        editingCollectionId = null
        val (scroll, col) = createSettingsPageContainer(SettingsPage.COLLECTIONS)
        val collections = TankStorage.getCollections(this)
        val totalFolders = collections.sumOf { it.folders.size }
        val tmdbSet = TankStorage.getTmdbApiKey(this).isNotBlank()
        val traktSet = TankStorage.getTraktClientId(this).isNotBlank()
        val focusTargets = HashMap<String, View>()

        val syncRow = addSettingRow(
            col,
            "Sync Collections from Nuvio Cloud",
            "Loaded: ${collections.size} collections ($totalFolders folders) • TMDB: ${if (tmdbSet) "Ready" else "Not set"} • Trakt: ${if (traktSet) "Ready" else "Not set"}.\nTap any collection below to Pin, Reorder, Hide/Show, or Manage its Folders.",
            { "Sync Now" }
        ) { _, _ ->
            if (TankStorage.getAccountSession(this) == null) {
                UiHelpers.showQuickToast(this, "Sign into Nuvio Cloud under Accounts first")
                return@addSettingRow
            }
            val sy = scroll.scrollY
            UiHelpers.showQuickToast(this, "Syncing Nuvio Cloud...")
            scope.launch {
                val res = NuvioCloudSync.syncAll(this@MainActivity, forceCollectionsProbe = true)
                UiHelpers.showQuickToast(this@MainActivity, res.summary, long = true)
                renderSettingsCollections(restoreScrollY = sy, restoreFocusKey = "col_sync")
            }
        }
        focusTargets["col_sync"] = syncRow

        if (collections.isEmpty()) {
            col.addView(TextView(this).apply {
                text = "No Collections synced yet.\n\n• If your Nuvio account uses Collections (e.g. from kaptain.stream), tap Sync Now above.\n• You can also upload a Kaptain / Desktop Nuvio backup JSON and configure TMDB / Trakt keys on your Local Phone Dashboard (http://$serverIp:8765 → Section 7)."
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 12.5f
                setPadding(UiHelpers.dp(context, 4), UiHelpers.dp(context, 12), 0, 0)
            })
        } else {
            addCategoryHeader(col, "YOUR COLLECTIONS (${collections.size})  •  CLICK TO PIN, REORDER OR EDIT FOLDERS")
            collections.forEachIndexed { idx, item ->
                val enabledFolders = item.folders.count { it.enabled }
                val pinTag = if (item.pinned) " • 📌 Pinned" else ""
                val tmdbCount = item.folders.sumOf { f -> f.sources.count { it.provider.equals("tmdb", true) } }
                val traktCount = item.folders.sumOf { f -> f.sources.count { it.provider.equals("trakt", true) } }
                val srcSummary = buildList {
                    add("$enabledFolders/${item.folders.size} folder(s)")
                    if (tmdbCount > 0) add("TMDB")
                    if (traktCount > 0) add("Trakt")
                }.joinToString(" • ")
                val key = "col_${item.id}"
                val row = addSettingRow(
                    col,
                    "${idx + 1}. ${item.title}",
                    "$srcSummary$pinTag",
                    {
                        val vis = if (item.enabled) "Visible" else "Hidden"
                        if (item.pinned) "📌 $vis  ▾" else "$vis  ▾"
                    }
                ) { rowView, _ ->
                    val sy = scroll.scrollY
                    val actions = mutableListOf<Pair<String, () -> Unit>>()
                    actions.add(
                        (if (item.enabled) "Hide Collection from Home" else "Show Collection on Home") to {
                            TankStorage.toggleCollectionEnabled(this, item.id)
                            renderSettingsCollections(restoreScrollY = sy, restoreFocusKey = key)
                        }
                    )
                    actions.add(
                        (if (item.pinned) "Unpin from Top of Home" else "📌 Pin to Top of Home") to {
                            TankStorage.toggleCollectionPinned(this, item.id)
                            renderSettingsCollections(restoreScrollY = sy, restoreFocusKey = key)
                        }
                    )
                    if (idx > 0) {
                        actions.add(
                            "↑ Move Up in Home Order" to {
                                TankStorage.moveCollection(this, item.id, -1)
                                renderSettingsCollections(restoreScrollY = sy, restoreFocusKey = key)
                            }
                        )
                    }
                    if (idx < collections.lastIndex) {
                        actions.add(
                            "↓ Move Down in Home Order" to {
                                TankStorage.moveCollection(this, item.id, +1)
                                renderSettingsCollections(restoreScrollY = sy, restoreFocusKey = key)
                            }
                        )
                    }
                    actions.add(
                        "Manage Folders (${enabledFolders}/${item.folders.size})  ▸" to {
                            editingCollectionId = item.id
                            renderSettingsCollectionFolders(item.id)
                        }
                    )
                    UiHelpers.showTvPickerDialog(
                        this,
                        item.title,
                        actions.map { it.first },
                        0,
                        rowView
                    ) { picked ->
                        actions.getOrNull(picked)?.second?.invoke()
                    }
                }
                focusTargets[key] = row
            }
        }

        currentSectionEntryTarget = { syncRow }
        if (restoreScrollY > 0 || restoreFocusKey != null) {
            scroll.post {
                scroll.scrollTo(0, restoreScrollY)
                restoreFocusKey?.let { focusTargets[it]?.requestFocus() }
            }
        } else {
            syncRow.post { syncRow.requestFocus() }
        }
    }

    private fun renderSettingsCollectionFolders(
        collectionId: String,
        restoreScrollY: Int = 0,
        restoreFocusKey: String? = null
    ) {
        val collection = TankStorage.getCollections(this).firstOrNull { it.id == collectionId }
        if (collection == null) {
            editingCollectionId = null
            renderSettingsCollections()
            return
        }
        editingCollectionId = collectionId
        contentHost.removeAllViews()

        val scroll = ScrollView(this).apply {
            val pad = UiHelpers.dp(context, 20)
            setPadding(pad, UiHelpers.dp(context, 16), pad, pad)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val focusTargets = HashMap<String, View>()

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 12) }
        }
        val backBtn = Button(this).apply {
            text = "← Collections"
            isAllCaps = false
            setTextColor(ThemeColors.ACCENT)
            textSize = 12f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 12) }
            setOnClickListener {
                editingCollectionId = null
                renderSettingsCollections()
            }
        }
        headerRow.addView(backBtn)
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "${collection.title} — Folders"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "${collection.folders.count { it.enabled }} of ${collection.folders.size} folders visible • Tap any folder to hide/show or reorder"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
        })
        headerRow.addView(titleCol)
        col.addView(headerRow)

        var firstRow: View? = null
        collection.folders.forEachIndexed { idx, folder ->
            val key = "fld_${folder.id}"
            val row = addSettingRow(
                col,
                "${idx + 1}. ${folder.title}",
                "${folder.sources.size} source(s)${if (folder.subtitle.isNotBlank()) " • ${folder.subtitle}" else ""}",
                { if (folder.enabled) "Visible  ▾" else "Hidden  ▾" }
            ) { rowView, _ ->
                val sy = scroll.scrollY
                val actions = mutableListOf<Pair<String, () -> Unit>>()
                actions.add(
                    (if (folder.enabled) "Hide Folder" else "Show Folder") to {
                        TankStorage.toggleCollectionFolderEnabled(this, collectionId, folder.id)
                        renderSettingsCollectionFolders(collectionId, restoreScrollY = sy, restoreFocusKey = key)
                    }
                )
                if (idx > 0) {
                    actions.add(
                        "↑ Move Folder Left / Earlier" to {
                            TankStorage.moveCollectionFolder(this, collectionId, folder.id, -1)
                            renderSettingsCollectionFolders(collectionId, restoreScrollY = sy, restoreFocusKey = key)
                        }
                    )
                }
                if (idx < collection.folders.lastIndex) {
                    actions.add(
                        "↓ Move Folder Right / Later" to {
                            TankStorage.moveCollectionFolder(this, collectionId, folder.id, +1)
                            renderSettingsCollectionFolders(collectionId, restoreScrollY = sy, restoreFocusKey = key)
                        }
                    )
                }
                UiHelpers.showTvPickerDialog(this, folder.title, actions.map { it.first }, 0, rowView) { picked ->
                    actions.getOrNull(picked)?.second?.invoke()
                }
            }
            if (firstRow == null) firstRow = row
            focusTargets[key] = row
        }

        scroll.addView(col)
        contentHost.addView(scroll)
        currentSectionEntryTarget = { firstRow ?: backBtn }

        if (restoreScrollY > 0 || restoreFocusKey != null) {
            scroll.post {
                scroll.scrollTo(0, restoreScrollY)
                restoreFocusKey?.let { focusTargets[it]?.requestFocus() }
            }
        } else {
            (firstRow ?: backBtn).post { (firstRow ?: backBtn).requestFocus() }
        }
    }

    private fun renderSettingsPlayback() {
        val (_, col) = createSettingsPageContainer(SettingsPage.PLAYBACK)

        addCategoryHeader(col, "AUDIO & ANIME LANGUAGE")

        val audioLangs = listOf(
            "en" to "English",
            "ja" to "Japanese",
            "es" to "Spanish",
            "fr" to "French",
            "hi" to "Hindi",
            "de" to "German",
            "auto" to "Stream Default"
        )
        val firstAudioRow = addSettingRow(
            col,
            "Movies & TV Shows Audio Language",
            "Automatically selects this language track & ranks matching streams higher",
            {
                val cur = TankStorage.getSettings(this).preferredAudioLang
                audioLangs.firstOrNull { it.first == cur }?.second ?: cur.uppercase()
            }
        ) { row, refresh ->
            val cur = TankStorage.getSettings(this).preferredAudioLang
            val curIdx = audioLangs.indexOfFirst { it.first == cur }.coerceAtLeast(0)
            UiHelpers.showTvPickerDialog(
                this, "Movies & TV Audio Language", audioLangs.map { it.second }, curIdx, row
            ) { idx ->
                TankStorage.updateSettings(this) { it.copy(preferredAudioLang = audioLangs[idx].first) }
                refresh()
            }
        }

        addSettingRow(
            col,
            "Anime Audio Preference (Movies & Series)",
            "Applies automatically to anime movies & anime series without changing regular Movies/TV",
            { AnimeAudioMode.fromKey(TankStorage.getSettings(this).preferredAnimeAudioLang).label }
        ) { row, refresh ->
            val cur = AnimeAudioMode.fromKey(TankStorage.getSettings(this).preferredAnimeAudioLang)
            val modes = AnimeAudioMode.entries
            UiHelpers.showTvPickerDialog(
                this, "Anime Audio Preference", modes.map { it.label }, modes.indexOf(cur).coerceAtLeast(0), row
            ) { idx ->
                TankStorage.updateSettings(this) { it.copy(preferredAnimeAudioLang = modes[idx].key) }
                refresh()
            }
        }

        addSettingRow(
            col,
            "Skip Audio Description (AD) & Commentary",
            "Filters out visually-impaired narration and commentary tracks automatically",
            { if (TankStorage.getSettings(this).skipAudioDescription) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(skipAudioDescription = !it.skipAudioDescription) }
            refresh()
        }

        addSettingRow(
            col,
            "Bluetooth / FFmpeg Audio Priority",
            "FFmpeg Preferred decodes 5.1/7.1 EAC3/AC3/DTS to stereo PCM cleanly over Bluetooth",
            { if (TankStorage.getSettings(this).preferFfmpegAudio) "FFmpeg Preferred" else "System Codec First" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(preferFfmpegAudio = !it.preferFfmpegAudio) }
            refresh()
        }

        val volPresets = listOf(25, 50, 75, 100, 125, 150, 175, 200)
        addSettingRow(
            col,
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
            col,
            "Night / Dialogue Mode (EQ)",
            "Cuts bass rumble (-7 dB) and lifts dialogue clarity (+4.5 dB)",
            { if (TankStorage.getSettings(this).nightMode) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(nightMode = !it.nightMode) }
            refresh()
        }

        val audioOffsets = listOf(-500, -400, -350, -300, -250, -200, -150, -100, -50, 0, 50, 100, 150, 200, 300, 500)
        addSettingRow(
            col,
            "Default Audio Sync Offset (Bluetooth A2DP)",
            "Negative ms compensates for late Bluetooth audio • Positive ms delays early audio (also adjustable live in player)",
            {
                val cur = TankStorage.getSettings(this).audioOffsetMs
                when {
                    cur == 0 -> "0 ms (Default)"
                    cur < 0 -> "$cur ms (Bluetooth)"
                    else -> "+$cur ms"
                }
            }
        ) { row, refresh ->
            val cur = TankStorage.getSettings(this).audioOffsetMs
            val curIdx = audioOffsets.indices.minByOrNull { kotlin.math.abs(audioOffsets[it] - cur) } ?: audioOffsets.indexOf(0)
            UiHelpers.showTvPickerDialog(
                this,
                "Default Audio Sync Offset",
                audioOffsets.map { ms ->
                    when {
                        ms == 0 -> "0 ms (Default)"
                        ms < 0 -> "$ms ms  (Audio Late / Bluetooth)"
                        else -> "+$ms ms  (Audio Early)"
                    }
                },
                curIdx,
                row
            ) { idx ->
                TankStorage.updateSettings(this) { it.copy(audioOffsetMs = audioOffsets[idx]) }
                refresh()
            }
        }

        addCategoryHeader(col, "SUBTITLES")

        val subLangs = listOf(
            "en" to "English",
            "off" to "Off (Disabled)",
            "es" to "Spanish",
            "fr" to "French",
            "ar" to "Arabic",
            "auto" to "Stream Default"
        )
        addSettingRow(
            col,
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
            col,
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
            col,
            "Custom Subtitle Font (.ttf / .otf)",
            "Upload fonts like Lexend Deca via the Local Phone Dashboard",
            { TankStorage.getSettings(this).customSubtitleFont.ifBlank { "System Default" } }
        ) { row, refresh ->
            val fonts = listOf("") + TankStorage.listCustomFonts(this)
            val labels = fonts.map { it.ifBlank { "System Default" } }
            val cur = TankStorage.getSettings(this).customSubtitleFont
            val curIdx = fonts.indexOf(cur).coerceAtLeast(0)
            UiHelpers.showTvPickerDialog(this, "Subtitle Font", labels, curIdx, row) { idx ->
                TankStorage.updateSettings(this) { it.copy(customSubtitleFont = fonts[idx]) }
                refresh()
            }
        }

        addSettingRow(
            col,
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
            col,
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

        addSettingRow(
            col,
            "Subtitle Font Weight",
            "Bold captions improve readability from across the room",
            { if (TankStorage.getSettings(this).subtitleBold) "Bold" else "Regular" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(subtitleBold = !it.subtitleBold) }
            refresh()
        }

        val subPercents = listOf(0, 1, 2, 3, 4, 5, 6, 8, 10, 12, 14, 16, 18, 20, 22, 25, 28, 30)
        addSettingRow(
            col,
            "Subtitle Bottom Position (%)",
            "Full-screen bottom offset (0% = true screen edge, also adjustable ±1% live in player)",
            { "${TankStorage.getSettings(this).subtitleBottomPercent}%" }
        ) { row, refresh ->
            val cur = TankStorage.getSettings(this).subtitleBottomPercent
            val curIdx = subPercents.indices.minByOrNull { kotlin.math.abs(subPercents[it] - cur) } ?: 6
            UiHelpers.showTvPickerDialog(
                this,
                "Subtitle Bottom Offset (%)",
                subPercents.map { pct ->
                    when (pct) {
                        0 -> "$pct%  (Bottom Edge)"
                        4 -> "$pct%  (Low)"
                        8 -> "$pct%  (Standard)"
                        14 -> "$pct%  (Raised)"
                        else -> "$pct%"
                    }
                },
                curIdx,
                row
            ) { idx ->
                TankStorage.updateSettings(this) { it.copy(subtitleBottomPercent = subPercents[idx]) }
                refresh()
            }
        }

        addCategoryHeader(col, "SMART SKIP, STREAMS & ENGINE")

        addSettingRow(
            col,
            "Skip Intro / Recap (IntroDB & AniSkip)",
            "Shows a Skip Intro pill during TV, anime & movie opening sequences",
            { if (TankStorage.getSettings(this).enableSkipIntro) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(enableSkipIntro = !it.enableSkipIntro) }
            refresh()
        }

        addSettingRow(
            col,
            "Auto-Skip Intros",
            "Automatically jumps past intros & recaps without pressing a button",
            { if (TankStorage.getSettings(this).autoSkipIntro) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(autoSkipIntro = !it.autoSkipIntro) }
            refresh()
        }

        addSettingRow(
            col,
            "YouTube SponsorBlock",
            "Automatically skips sponsored segments & self-promos in built-in YouTube",
            { if (TankStorage.getSettings(this).enableSponsorBlock) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(enableSponsorBlock = !it.enableSponsorBlock) }
            refresh()
        }

        addSettingRow(
            col,
            "YouTube DeArrow Clean Titles",
            "Replaces clickbait YouTube titles with community-curated titles",
            { if (TankStorage.getSettings(this).enableDeArrow) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(enableDeArrow = !it.enableDeArrow) }
            refresh()
        }

        addSettingRow(
            col,
            "Hardware-Aware Stream Sorting",
            "Ranks 1080p/720p H.264 & preferred language above 4K/10-bit HEVC",
            { if (TankStorage.getSettings(this).hardwareAwareSort) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(hardwareAwareSort = !it.hardwareAwareSort) }
            refresh()
        }

        addSettingRow(
            col,
            "Auto-Failover on Decode Error / Slideshow",
            "Automatically tries the next compatible stream if decode fails or drops frames",
            { if (TankStorage.getSettings(this).autoFailover) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(autoFailover = !it.autoFailover) }
            refresh()
        }

        addSettingRow(
            col,
            "Show Stream Info Banner on Start",
            "Briefly shows resolution, codec, active decoder & bitrate when playback starts",
            { if (TankStorage.getSettings(this).showStreamInfoOnStart) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(showStreamInfoOnStart = !it.showStreamInfoOnStart) }
            refresh()
        }

        addSettingRow(
            col,
            "Playback Engine",
            "Internal ExoPlayer includes FFmpeg audio, 0–200% volume & clean subtitles",
            { if (TankStorage.getSettings(this).useExternalPlayer) "External Player" else "Internal ExoPlayer" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(useExternalPlayer = !it.useExternalPlayer) }
            refresh()
        }

        currentSectionEntryTarget = { firstAudioRow }
        firstAudioRow.post { firstAudioRow.requestFocus() }
    }

    private fun renderSettingsLiveTv(restoreScrollY: Int = 0, restoreFocusKey: String? = null) {
        val (scroll, col) = createSettingsPageContainer(SettingsPage.LIVE_TV)
        val focusTargets = HashMap<String, View>()

        val showTabRow = addSettingRow(
            col,
            "Show Live TV Tab in Sidebar",
            "Hide Live TV from the left navigation rail if you prefer to keep IPTV separate",
            { if (TankStorage.getSettings(this).showLiveTvTab) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(showLiveTvTab = !it.showLiveTvTab) }
            applyLiveTvVisibility()
            refresh()
        }
        focusTargets["live_tab"] = showTabRow

        addSettingRow(
            col,
            "Hide Channel Quality / Resolution Tags (Fire TV Stick Safe)",
            "Pick exactly which tags (4K, 8K, UHD, HDR, HEVC 10-bit, RAW) to filter out — leave 8K unchecked if your provider mislabels 1080p streams as 8K",
            {
                val tags = TankStorage.getSettings(this).hiddenLiveQualityTags
                if (tags.isEmpty()) "None  ▾" else "${tags.joinToString(", ")}  ▾"
            }
        ) { rowView, refresh ->
            val curTags = TankStorage.getSettings(this).hiddenLiveQualityTags
            UiHelpers.showTvMultiToggleDialog(
                context = this,
                title = "Hide Live TV Quality Tags",
                subtitle = "Checked [✓] tags are hidden from Live TV channel lists",
                items = MediaClassifier.LIVE_QUALITY_FILTER_OPTIONS,
                initialCheckedKeys = curTags,
                applyLabel = "Save Filter",
                restoreFocusTo = rowView
            ) { nextTags ->
                TankStorage.updateSettings(this) {
                    it.copy(
                        hiddenLiveQualityTags = nextTags,
                        hide4kLiveChannels = nextTags.isNotEmpty()
                    )
                }
                refresh()
                UiHelpers.showQuickToast(
                    this,
                    if (nextTags.isEmpty()) "All quality tags visible" else "Hiding: ${nextTags.joinToString(", ")}"
                )
            }
        }

        val hiddenGroupsRow = addSettingRow(
            col,
            "Hidden Live TV Groups",
            "Hide groups via ☰ Menu / long-press OK on any channel in Live TV • Click here to unhide",
            { "${TankStorage.getHiddenLiveGroups(this).size} hidden  ▾" }
        ) { rowView, refresh ->
            val hidden = TankStorage.getHiddenLiveGroups(this).sorted()
            if (hidden.isEmpty()) {
                UiHelpers.showQuickToast(this, "No hidden Live TV groups yet (press ☰ / hold OK on a channel in Live TV to hide its group)", long = true)
                return@addSettingRow
            }
            val options = listOf("Unhide All Groups (${hidden.size})") + hidden.map { "Unhide: $it" }
            UiHelpers.showTvPickerDialog(this, "Hidden Live TV Groups", options, 0, rowView) { picked ->
                if (picked == 0) {
                    hidden.forEach { TankStorage.toggleHiddenLiveGroup(this, it) }
                    UiHelpers.showQuickToast(this, "All Live TV groups unhidden")
                } else {
                    val grp = hidden[picked - 1]
                    TankStorage.toggleHiddenLiveGroup(this, grp)
                    UiHelpers.showQuickToast(this, "Unhid group: $grp")
                }
                refresh()
            }
        }
        focusTargets["live_hidden_groups"] = hiddenGroupsRow

        val hiddenChannelsRow = addSettingRow(
            col,
            "Hidden Individual Live TV Channels",
            "Hide channels via ☰ Menu / long-press OK in Live TV • Click here to unhide",
            { "${TankStorage.getHiddenLiveChannels(this).size} hidden  ▾" }
        ) { rowView, refresh ->
            val hidden = TankStorage.getHiddenLiveChannels(this).sorted()
            if (hidden.isEmpty()) {
                UiHelpers.showQuickToast(this, "No hidden channels yet (press ☰ / hold OK on a channel in Live TV to hide it)", long = true)
                return@addSettingRow
            }
            val options = listOf("Unhide All Channels (${hidden.size})") + hidden.map { key ->
                "Unhide: ${key.substringBefore("|")}"
            }
            UiHelpers.showTvPickerDialog(this, "Hidden Live TV Channels", options, 0, rowView) { picked ->
                if (picked == 0) {
                    hidden.forEach { TankStorage.toggleHiddenLiveChannel(this, it) }
                    UiHelpers.showQuickToast(this, "All Live TV channels unhidden")
                } else {
                    val chKey = hidden[picked - 1]
                    TankStorage.toggleHiddenLiveChannel(this, chKey)
                    UiHelpers.showQuickToast(this, "Unhid channel: ${chKey.substringBefore("|")}")
                }
                refresh()
            }
        }
        focusTargets["live_hidden_chs"] = hiddenChannelsRow

        addSettingRow(
            col,
            "Configure M3U / XMLTV EPG / Xtream Codes",
            "Open Local Phone Dashboard QR (http://$serverIp:8765) to manage playlists & EPG",
            { "Open  ▸" }
        ) { _, _ -> openSettingsPage(SettingsPage.ACCOUNTS) }

        addSettingRow(
            col,
            "Clear Live TV & EPG Cache",
            "Forces a fresh reload of your m3u4u playlist and XMLTV guide",
            { "Run" }
        ) { _, _ ->
            LiveTvEngine.clearCache()
            UiHelpers.showQuickToast(this, "Live TV & EPG cache cleared")
        }

        currentSectionEntryTarget = { showTabRow }
        if (restoreScrollY > 0 || restoreFocusKey != null) {
            scroll.post {
                scroll.scrollTo(0, restoreScrollY)
                restoreFocusKey?.let { focusTargets[it]?.requestFocus() }
            }
        } else {
            showTabRow.post { showTabRow.requestFocus() }
        }
    }

    private fun renderSettingsAccountsAndAddons(restoreScrollY: Int = 0, restoreFocusKey: String? = null) {
        val (scroll, col) = createSettingsPageContainer(SettingsPage.ACCOUNTS)
        val focusTargets = HashMap<String, View>()

        // Two Clearly Distinguished Cards: Blue = Nuvio Cloud (nuvio.tv) | Green = Local Phone Dashboard (LAN)
        val dualCardsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 14) }
        }

        // CARD 1: BLUE — NUVIO CLOUD ACCOUNT (nuvio.tv)
        val account = TankStorage.getAccountSession(this)
        val cloudCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiHelpers.roundedBg(
                context, Color.parseColor("#111B2E"), Color.parseColor("#3B82F6"), strokeDp = 1, radiusDp = 12
            )
            val p = UiHelpers.dp(context, 14)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                .apply { rightMargin = UiHelpers.dp(context, 10) }
        }
        cloudCard.addView(UiHelpers.makeBadge(this, "NUVIO CLOUD (nuvio.tv)", Color.parseColor("#1D4ED8"), Color.WHITE))
        cloudCard.addView(TextView(this).apply {
            text = if (account != null) account.email else "Not Signed In"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, UiHelpers.dp(context, 8), 0, UiHelpers.dp(context, 3))
        })
        cloudCard.addView(TextView(this).apply {
            text = if (account != null) {
                val activeProf = account.profiles.firstOrNull { it.profileIndex == account.activeProfileIndex }
                "Profile: ${activeProf?.name ?: "Main"} • Syncs addons, full library, Continue Watching & Collections."
            } else {
                "Sign in with 1-tap QR approval on nuvio.tv to pull your addons, Continue Watching, library & collections."
            }
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        })

        val cloudBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (account == null) {
            val qrBtn = Button(this).apply {
                text = "1-Tap nuvio.tv QR Sign-In"
                isAllCaps = false
                setTextColor(Color.WHITE)
                textSize = 12f
                background = UiHelpers.focusableBg(context, normalColor = Color.parseColor("#1D4ED8"))
                val h = UiHelpers.dp(context, 13)
                val v = UiHelpers.dp(context, 8)
                setPadding(h, v, h, v)
                setOnClickListener { showNuvioQrLoginDialog(this) }
            }
            focusTargets["cloud_qr"] = qrBtn
            cloudBtnRow.addView(qrBtn)
        } else {
            val syncBtn = Button(this).apply {
                text = "Sync Now"
                isAllCaps = false
                setTextColor(Color.WHITE)
                textSize = 11.5f
                background = UiHelpers.focusableBg(context, normalColor = Color.parseColor("#1D4ED8"))
                val h = UiHelpers.dp(context, 11)
                val v = UiHelpers.dp(context, 7)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(context, 6) }
                setOnClickListener {
                    val sy = scroll.scrollY
                    UiHelpers.showQuickToast(this@MainActivity, "Syncing Nuvio Cloud...")
                    scope.launch {
                        val res = NuvioCloudSync.syncAll(this@MainActivity, forceCollectionsProbe = true)
                        NuvioCloudSync.hydrateMissingProgressMeta(this@MainActivity)
                        cachedHomeCatalogRows = emptyList()
                        UiHelpers.showQuickToast(this@MainActivity, res.summary, long = true)
                        renderSettingsAccountsAndAddons(restoreScrollY = sy, restoreFocusKey = "cloud_sync")
                    }
                }
            }
            focusTargets["cloud_sync"] = syncBtn
            cloudBtnRow.addView(syncBtn)
            if (account.profiles.size > 1) {
                val profBtn = Button(this).apply {
                    text = "Profile"
                    isAllCaps = false
                    setTextColor(ThemeColors.TEXT_PRIMARY)
                    textSize = 11.5f
                    background = UiHelpers.focusableBg(context)
                    val h = UiHelpers.dp(context, 10)
                    val v = UiHelpers.dp(context, 7)
                    setPadding(h, v, h, v)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = UiHelpers.dp(context, 6) }
                    setOnClickListener {
                        val sy = scroll.scrollY
                        val curIdx = account.profiles.indexOfFirst { it.profileIndex == account.activeProfileIndex }.coerceAtLeast(0)
                        UiHelpers.showTvPickerDialog(
                            this@MainActivity,
                            "Switch Nuvio Profile",
                            account.profiles.map { it.name },
                            curIdx,
                            this
                        ) { picked ->
                            val prof = account.profiles[picked]
                            TankStorage.saveAccountSession(this@MainActivity, account.copy(activeProfileIndex = prof.profileIndex))
                            updateClockAndProfile()
                            UiHelpers.showQuickToast(this@MainActivity, "Syncing ${prof.name}...")
                            scope.launch {
                                val res = NuvioCloudSync.syncAll(this@MainActivity, forceCollectionsProbe = true)
                                NuvioCloudSync.hydrateMissingProgressMeta(this@MainActivity)
                                cachedHomeCatalogRows = emptyList()
                                UiHelpers.showQuickToast(this@MainActivity, res.summary, long = true)
                                renderSettingsAccountsAndAddons(restoreScrollY = sy, restoreFocusKey = "cloud_profile")
                            }
                        }
                    }
                }
                focusTargets["cloud_profile"] = profBtn
                cloudBtnRow.addView(profBtn)
            }
            val signOutBtn = Button(this).apply {
                text = "Sign Out"
                isAllCaps = false
                setTextColor(Color.WHITE)
                textSize = 11.5f
                background = UiHelpers.focusableBg(context, normalColor = ThemeColors.DANGER)
                val h = UiHelpers.dp(context, 10)
                val v = UiHelpers.dp(context, 7)
                setPadding(h, v, h, v)
                setOnClickListener {
                    val sy = scroll.scrollY
                    TankStorage.saveAccountSession(this@MainActivity, null)
                    updateClockAndProfile()
                    UiHelpers.showQuickToast(this@MainActivity, "Signed out of Nuvio")
                    renderSettingsAccountsAndAddons(restoreScrollY = sy, restoreFocusKey = "cloud_qr")
                }
            }
            focusTargets["cloud_signout"] = signOutBtn
            cloudBtnRow.addView(signOutBtn)
        }
        cloudCard.addView(cloudBtnRow)

        // CARD 2: GREEN — LOCAL PHONE DASHBOARD (LAN Web Server)
        val lanUrl = "http://$serverIp:8765"
        val lanCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiHelpers.roundedBg(
                context, Color.parseColor("#0F241B"), Color.parseColor("#22C55E"), strokeDp = 1, radiusDp = 12
            )
            val p = UiHelpers.dp(context, 14)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        val lanInfo = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = UiHelpers.dp(context, 10) }
        }
        lanInfo.addView(UiHelpers.makeBadge(this, "LOCAL PHONE DASHBOARD (WI-FI)", Color.parseColor("#15803D"), Color.WHITE))
        lanInfo.addView(TextView(this).apply {
            text = lanUrl
            setTextColor(Color.parseColor("#86EFAC"))
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, UiHelpers.dp(context, 7), 0, UiHelpers.dp(context, 3))
        })
        lanInfo.addView(TextView(this).apply {
            text = "TV Remote (/remote), IPTV M3U/EPG, Collections file import & TMDB/Trakt keys, Subtitle fonts & File Backup/Restore.\n$serverStatus"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 10.5f
        })
        lanCard.addView(lanInfo)
        val lanQrIv = ImageView(this).apply {
            val sz = UiHelpers.dp(context, 112)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setBackgroundColor(Color.WHITE)
        }
        val existingQr = cachedLanQrBitmap
        if (cachedLanQrUrl == lanUrl && existingQr != null && !existingQr.isRecycled) {
            lanQrIv.setImageBitmap(existingQr)
        } else {
            scope.launch(Dispatchers.Default) {
                val bmp = UiHelpers.generateQrBitmap(lanUrl, 280)
                withContext(Dispatchers.Main) {
                    cachedLanQrUrl = lanUrl
                    cachedLanQrBitmap = bmp
                    lanQrIv.setImageBitmap(bmp)
                }
            }
        }
        lanCard.addView(lanQrIv)

        dualCardsRow.addView(cloudCard)
        dualCardsRow.addView(lanCard)
        col.addView(dualCardsRow)

        addSettingRow(
            col,
            "Nuvio Cloud Two-Way Sync",
            "Pushes Library & Watch Progress back to your Nuvio account (non-destructive)",
            { if (TankStorage.getSettings(this).cloudPushEnabled) "ON" else "OFF" }
        ) { _, refresh ->
            TankStorage.updateSettings(this) { it.copy(cloudPushEnabled = !it.cloudPushEnabled) }
            refresh()
        }

        // Installed Addons Header + Manual Add
        val addons = TankStorage.getAddons(this)
        val addonHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiHelpers.dp(context, 10)
                bottomMargin = UiHelpers.dp(context, 8)
            }
        }
        addonHeader.addView(TextView(this).apply {
            text = "Installed Addons (${addons.size})  •  Order = Stream Priority"
            setTextColor(ThemeColors.ACCENT)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        addonHeader.addView(Button(this).apply {
            text = "+ Add Manifest URL"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 11.5f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            setOnClickListener { showManualAddonDialog(this) }
        })
        col.addView(addonHeader)

        addons.forEachIndexed { idx, addon ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.roundedBg(
                    context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 8
                )
                val p = UiHelpers.dp(context, 11)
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
                if (addon.hasMeta) add("Meta")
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

            if (idx > 0) {
                val upKey = "up_${addon.manifestUrl}"
                val upBtn = Button(this).apply {
                    text = "↑"
                    setTextColor(ThemeColors.TEXT_PRIMARY)
                    textSize = 12f
                    background = UiHelpers.focusableBg(context)
                    val h = UiHelpers.dp(context, 10)
                    val v = UiHelpers.dp(context, 6)
                    setPadding(h, v, h, v)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = UiHelpers.dp(context, 5) }
                    setOnClickListener {
                        val sy = scroll.scrollY
                        TankStorage.moveAddon(this@MainActivity, addon.manifestUrl, -1)
                        contentHost.removeAllViews()
                        renderSettingsAccountsAndAddons(restoreScrollY = sy, restoreFocusKey = upKey)
                    }
                }
                focusTargets[upKey] = upBtn
                row.addView(upBtn)
            }

            if (idx < addons.lastIndex) {
                val dnKey = "dn_${addon.manifestUrl}"
                val dnBtn = Button(this).apply {
                    text = "↓"
                    setTextColor(ThemeColors.TEXT_PRIMARY)
                    textSize = 12f
                    background = UiHelpers.focusableBg(context)
                    val h = UiHelpers.dp(context, 10)
                    val v = UiHelpers.dp(context, 6)
                    setPadding(h, v, h, v)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = UiHelpers.dp(context, 5) }
                    setOnClickListener {
                        val sy = scroll.scrollY
                        TankStorage.moveAddon(this@MainActivity, addon.manifestUrl, +1)
                        contentHost.removeAllViews()
                        renderSettingsAccountsAndAddons(restoreScrollY = sy, restoreFocusKey = dnKey)
                    }
                }
                focusTargets[dnKey] = dnBtn
                row.addView(dnBtn)
            }

            if (addon.manifestUrl != TankStorage.DEFAULT_CINEMETA) {
                row.addView(Button(this).apply {
                    text = "Remove"
                    isAllCaps = false
                    setTextColor(Color.WHITE)
                    textSize = 11.5f
                    background = UiHelpers.focusableBg(context, normalColor = ThemeColors.DANGER)
                    val h = UiHelpers.dp(context, 11)
                    val v = UiHelpers.dp(context, 6)
                    setPadding(h, v, h, v)
                    setOnClickListener {
                        val sy = scroll.scrollY
                        val neighborUrl = addons.getOrNull(idx + 1)?.manifestUrl
                            ?: addons.getOrNull(idx - 1)?.manifestUrl
                        TankStorage.removeAddon(this@MainActivity, addon.manifestUrl)
                        cachedHomeCatalogRows = emptyList()
                        contentHost.removeAllViews()
                        renderSettingsAccountsAndAddons(restoreScrollY = sy, restoreFocusKey = neighborUrl?.let { "dn_$it" })
                    }
                })
            }
            col.addView(row)
        }

        val defaultFocus = focusTargets["cloud_sync"] ?: focusTargets["cloud_qr"]
        currentSectionEntryTarget = { defaultFocus }
        if (restoreScrollY > 0 || restoreFocusKey != null) {
            scroll.post {
                scroll.scrollTo(0, restoreScrollY)
                restoreFocusKey?.let { focusTargets[it]?.requestFocus() }
            }
        } else {
            defaultFocus?.post { defaultFocus.requestFocus() }
        }
    }

    private fun renderSettingsSystem(restoreScrollY: Int = 0, restoreFocusKey: String? = null) {
        val (scroll, col) = createSettingsPageContainer(SettingsPage.SYSTEM)
        val focusTargets = HashMap<String, View>()

        val accentRow = addSettingRow(
            col,
            "Accent Color",
            "Customize focus rings, progress bars & active highlights across the app",
            { ThemeColors.accentLabel(TankStorage.getSettings(this).accentColor) }
        ) { row, _ ->
            val sy = scroll.scrollY
            val cur = TankStorage.getSettings(this).accentColor
            val curIdx = ThemeColors.ACCENT_PRESETS.indexOfFirst { it.first == cur }.coerceAtLeast(0)
            UiHelpers.showTvPickerDialog(
                this,
                "Choose Accent Color",
                ThemeColors.ACCENT_PRESETS.map { it.second },
                curIdx,
                row
            ) { idx ->
                val chosen = ThemeColors.ACCENT_PRESETS[idx].first
                TankStorage.updateSettings(this) { it.copy(accentColor = chosen) }
                ThemeColors.applyAccent(chosen)
                updateRailStyles()
                renderSettingsSystem(restoreScrollY = sy, restoreFocusKey = "sys_accent")
            }
        }
        focusTargets["sys_accent"] = accentRow

        addSettingRow(
            col,
            "Auto-Collapse Sidebar to Icons",
            "Shrinks the left navigation rail to compact icons while browsing content and expands automatically when you move left into it",
            { if (TankStorage.getSettings(this).autoCollapseSidebar) "ON (Icon Rail)" else "OFF (Always Expanded)" }
        ) { _, refresh ->
            val updated = TankStorage.updateSettings(this) { it.copy(autoCollapseSidebar = !it.autoCollapseSidebar) }
            applyRailExpandedState(!updated.autoCollapseSidebar)
            refresh()
        }

        val dohOptions = listOf(
            "system" to "System DNS",
            "cloudflare" to "Cloudflare (1.1.1.1)",
            "google" to "Google (8.8.8.8)",
            "quad9" to "Quad9 (9.9.9.9)",
            "adguard" to "AdGuard DNS"
        )
        addSettingRow(
            col,
            "DNS over HTTPS (Encrypted DNS)",
            "Bypasses ISP DNS blocks across addons, YouTube & streams",
            {
                val cur = TankStorage.getSettings(this).dohProvider
                dohOptions.firstOrNull { it.first == cur }?.second ?: "System DNS"
            }
        ) { row, refresh ->
            val cur = TankStorage.getSettings(this).dohProvider
            val curIdx = dohOptions.indexOfFirst { it.first == cur }.coerceAtLeast(0)
            UiHelpers.showTvPickerDialog(this, "DNS over HTTPS", dohOptions.map { it.second }, curIdx, row) { idx ->
                TankStorage.updateSettings(this) { it.copy(dohProvider = dohOptions[idx].first) }
                NetworkClient.rebuildForDnsChange()
                refresh()
                UiHelpers.showQuickToast(this, "DNS switched to ${dohOptions[idx].second}")
            }
        }

        addSettingRow(
            col,
            "Refresh Addon Manifests",
            "Re-fetches all addon catalogs & dynamic genre lists from your installed addons",
            { "Run" }
        ) { _, _ ->
            UiHelpers.showQuickToast(this, "Refreshing addon manifests...")
            scope.launch(Dispatchers.IO) {
                TankStorage.refreshAddonManifests(this@MainActivity)
                withContext(Dispatchers.Main) {
                    cachedHomeCatalogRows = emptyList()
                    UiHelpers.showQuickToast(this@MainActivity, "Addon manifests refreshed!")
                }
            }
        }

        addSettingRow(
            col,
            "Clear Poster, YouTube Prefetch & Live TV Cache",
            "Frees RAM if the Fire TV Stick feels sluggish after long browsing sessions",
            { "Run" }
        ) { _, _ ->
            Coil.imageLoader(this).memoryCache?.clear()
            YouTubeStreamPrefetcher.clear()
            LiveTvEngine.clearCache()
            UiHelpers.showQuickToast(this, "Caches cleared")
        }

        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val availMb = mi.availMem / (1024 * 1024)
        val totalMb = mi.totalMem / (1024 * 1024)

        col.addView(TextView(this).apply {
            text = "Device: ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • RAM: ${availMb}MB free / ${totalMb}MB total • Nuvio Tank v0.8.4"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
            setPadding(UiHelpers.dp(context, 4), UiHelpers.dp(context, 14), 0, 0)
        })

        currentSectionEntryTarget = { accentRow }
        if (restoreScrollY > 0 || restoreFocusKey != null) {
            scroll.post {
                scroll.scrollTo(0, restoreScrollY)
                restoreFocusKey?.let { focusTargets[it]?.requestFocus() }
            }
        } else {
            accentRow.post { accentRow.requestFocus() }
        }
    }

    // =========================================================================
    // Helpers: Detail Nav, Phone Server + Remote Cast, QR Dialogs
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

    private fun handleRemoteCast(rawUrl: String) {
        val url = rawUrl.trim()
        UiHelpers.showQuickToast(this, "Launching cast from phone...")
        if (YouTubeEngine.isYouTubeUrl(url)) {
            val vid = YouTubeEngine.extractVideoId(url)
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("contentId", "yt_$vid")
                    .putExtra("type", "youtube")
                    .putExtra("contentName", "YouTube Cast")
                    .putExtra("displayTitle", "YouTube Cast")
                    .putExtra("pendingYoutubeVideoId", vid)
                    .putExtra("pendingYoutubeThumb", "https://i.ytimg.com/vi/$vid/hqdefault.jpg")
            )
        } else {
            val isLive = url.lowercase().contains(".m3u8") || url.lowercase().endsWith(".ts")
            val castStream = listOf(StreamItem("Remote Cast", url.substringAfterLast("/").ifBlank { "Cast Stream" }, url, null, emptyMap()))
            val sessionId = PlaybackSessionStore.put(streams = castStream)
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("sessionId", sessionId)
                    .putExtra("contentId", "cast_${url.hashCode()}")
                    .putExtra("type", if (isLive) "live" else "movie")
                    .putExtra("contentName", "Remote Cast")
                    .putExtra("displayTitle", "Cast • ${url.substringAfterLast("/").take(42)}")
                    .putExtra("isLiveTv", isLive)
                    .putExtra("streamIndex", 0)
            )
        }
    }

    private fun startConfigServer() {
        serverIp = UiHelpers.getLocalIpAddress()
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                PhoneConfigServer(
                    context = this@MainActivity,
                    port = 8765,
                    onConfigChanged = {
                        scope.launch {
                            NuvioCloudSync.hydrateMissingProgressMeta(this@MainActivity)
                            updateClockAndProfile()
                            updateRailStyles()
                            applyLiveTvVisibility()
                            cachedHomeCatalogRows = emptyList()
                            UiHelpers.showQuickToast(this@MainActivity, "Updated from phone")
                            if (activeSection == Section.HOME && activeCollectionFolder == null) {
                                renderHome()
                            } else if (activeSection == Section.SETTINGS || activeSection == Section.LIVE_TV) {
                                renderCurrentSection()
                            }
                        }
                    },
                    onRemoteCast = { castUrl ->
                        runOnUiThread { handleRemoteCast(castUrl) }
                    }
                ).also { it.start() }
            }
            withContext(Dispatchers.Main) {
                result.onSuccess {
                    server = it
                    serverStatus = "Server active on port 8765"
                }.onFailure { err ->
                    serverStatus = "Server error: ${err.javaClass.simpleName}"
                }
                if (activeSection == Section.SETTINGS && activeSettingsPage == SettingsPage.ACCOUNTS) {
                    renderCurrentSection()
                }
            }
        }
    }

    private fun installAddonUrl(rawUrl: String) {
        val clean = rawUrl.trim()
            .replaceFirst(Regex("^stremio://", RegexOption.IGNORE_CASE), "https://")
        if (!clean.startsWith("http")) {
            UiHelpers.showQuickToast(this, "URL must start with https:// or stremio://")
            return
        }
        UiHelpers.showQuickToast(this, "Installing addon...")
        scope.launch(Dispatchers.IO) {
            val added = TankStorage.addAddon(this@MainActivity, clean)
            withContext(Dispatchers.Main) {
                cachedHomeCatalogRows = emptyList()
                UiHelpers.showQuickToast(this@MainActivity, "Installed: ${added.name} (${added.catalogs.size} catalogs)", long = true)
                if (activeSection == Section.SETTINGS && activeSettingsPage == SettingsPage.ACCOUNTS) {
                    renderCurrentSection()
                }
            }
        }
    }

    private fun showNuvioQrLoginDialog(restoreFocusTo: View) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        var pollJob: Job? = null

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiHelpers.roundedBg(this@MainActivity, ThemeColors.BG_RAIL, Color.parseColor("#3B82F6"), 2, 12)
            val p = UiHelpers.dp(context, 20)
            setPadding(p, p, p, p)
        }
        panel.addView(UiHelpers.makeBadge(this, "NUVIO CLOUD SIGN-IN", Color.parseColor("#1D4ED8"), Color.WHITE))
        panel.addView(TextView(this).apply {
            text = "1-Tap nuvio.tv Account Link"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, UiHelpers.dp(context, 8), 0, 0)
        })
        val statusTv = TextView(this).apply {
            text = "Requesting nuvio.tv sign-in code..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 6), 0, UiHelpers.dp(context, 12))
        }
        panel.addView(statusTv)

        val qrIv = ImageView(this).apply {
            val sz = UiHelpers.dp(context, 190)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
        }
        panel.addView(qrIv)

        val codeTv = TextView(this).apply {
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 22f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 10), 0, UiHelpers.dp(context, 4))
            visibility = View.GONE
        }
        panel.addView(codeTv)

        val urlTv = TextView(this).apply {
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, UiHelpers.dp(context, 12))
            visibility = View.GONE
        }
        panel.addView(urlTv)

        val cancelBtn = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 18)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            setOnClickListener { dialog.dismiss() }
        }
        panel.addView(cancelBtn)

        dialog.setContentView(panel)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setOnDismissListener {
            pollJob?.cancel()
            restoreFocusTo.post { restoreFocusTo.requestFocus() }
        }
        dialog.show()
        cancelBtn.post { cancelBtn.requestFocus() }

        pollJob = scope.launch {
            val start = NuvioCloudSync.startQrLogin()
            if (start.error != null || start.deviceCode.isBlank()) {
                statusTv.text = start.error ?: "Could not start nuvio.tv QR login."
                return@launch
            }

            qrIv.setImageBitmap(UiHelpers.generateQrBitmap(start.qrUrl, 380))
            qrIv.visibility = View.VISIBLE
            codeTv.text = start.userCode
            codeTv.visibility = View.VISIBLE
            urlTv.text = start.verificationUri
            urlTv.visibility = View.VISIBLE
            statusTv.text = "Scan with your phone camera & tap Approve on nuvio.tv"

            var intervalSec = start.pollIntervalSec.coerceAtLeast(2)
            while (dialog.isShowing) {
                delay(intervalSec * 1000L)
                when (val poll = NuvioCloudSync.pollQrLogin(start.deviceCode, start.deviceNonce)) {
                    is NuvioQrPollResult.Pending -> {
                        poll.nextIntervalSec?.let { intervalSec = it.coerceAtLeast(2) }
                    }
                    is NuvioQrPollResult.Approved -> {
                        statusTv.text = "Approved! Syncing addons, Continue Watching, library & collections..."
                        val syncRes = NuvioCloudSync.exchangeQrLogin(
                            this@MainActivity,
                            start.deviceCode,
                            start.deviceNonce
                        )
                        if (syncRes.success) {
                            NuvioCloudSync.hydrateMissingProgressMeta(this@MainActivity)
                            updateClockAndProfile()
                            cachedHomeCatalogRows = emptyList()
                            UiHelpers.showQuickToast(this@MainActivity, syncRes.summary, long = true)
                            dialog.dismiss()
                            renderCurrentSection()
                        } else {
                            statusTv.text = syncRes.summary
                        }
                        return@launch
                    }
                    is NuvioQrPollResult.Terminal -> {
                        statusTv.text = poll.reason
                        return@launch
                    }
                }
            }
        }
    }

    private fun showYouTubeQrLoginDialog(restoreFocusTo: View) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        var pollJob: Job? = null

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiHelpers.roundedBg(this@MainActivity, ThemeColors.BG_RAIL, Color.parseColor("#EF4444"), 2, 12)
            val p = UiHelpers.dp(context, 20)
            setPadding(p, p, p, p)
        }
        panel.addView(UiHelpers.makeBadge(this, "GOOGLE / YOUTUBE TV SIGN-IN", Color.parseColor("#B91C1C"), Color.WHITE))
        panel.addView(TextView(this).apply {
            text = "Link Your YouTube Account"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, UiHelpers.dp(context, 8), 0, 0)
        })
        val statusTv = TextView(this).apply {
            text = "Requesting Google TV device code..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 6), 0, UiHelpers.dp(context, 12))
        }
        panel.addView(statusTv)

        val qrIv = ImageView(this).apply {
            val sz = UiHelpers.dp(context, 185)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
        }
        panel.addView(qrIv)

        val codeTv = TextView(this).apply {
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 22f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 10), 0, UiHelpers.dp(context, 4))
            visibility = View.GONE
        }
        panel.addView(codeTv)

        val urlTv = TextView(this).apply {
            setTextColor(ThemeColors.ACCENT)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, UiHelpers.dp(context, 12))
            visibility = View.GONE
        }
        panel.addView(urlTv)

        val cancelBtn = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 18)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            setOnClickListener { dialog.dismiss() }
        }
        panel.addView(cancelBtn)

        dialog.setContentView(panel)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setOnDismissListener {
            pollJob?.cancel()
            restoreFocusTo.post { restoreFocusTo.requestFocus() }
        }
        dialog.show()
        cancelBtn.post { cancelBtn.requestFocus() }

        pollJob = scope.launch {
            val start = YouTubeAuthEngine.startDeviceLogin(this@MainActivity)
            if (start.error != null || start.deviceCode.isBlank()) {
                statusTv.text = start.error ?: "Could not start Google TV sign-in."
                return@launch
            }

            qrIv.setImageBitmap(UiHelpers.generateQrBitmap(start.verificationUrlComplete, 360))
            qrIv.visibility = View.VISIBLE
            codeTv.text = start.userCode
            codeTv.visibility = View.VISIBLE
            urlTv.text = start.verificationUrl
            urlTv.visibility = View.VISIBLE
            statusTv.text = "Scan QR to auto-fill code on Google (or open http://$serverIp:8765 on your phone)"

            var intervalSec = start.intervalSec.coerceAtLeast(3)
            while (dialog.isShowing) {
                delay(intervalSec * 1000L)
                when (val poll = YouTubeAuthEngine.pollDeviceLogin(this@MainActivity, start.deviceCode, intervalSec)) {
                    is YouTubePollResult.Pending -> Unit
                    is YouTubePollResult.SlowDown -> intervalSec = poll.nextIntervalSec
                    is YouTubePollResult.Approved -> {
                        UiHelpers.showQuickToast(this@MainActivity, "YouTube signed in! Loading Subscriptions...", long = true)
                        dialog.dismiss()
                        renderYouTube()
                        return@launch
                    }
                    is YouTubePollResult.Failed -> {
                        statusTv.text = poll.reason
                        return@launch
                    }
                }
            }
        }
    }

    private fun showLocalPhoneDashboardQrDialog(restoreFocusTo: View) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val lanUrl = "http://$serverIp:8765"

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiHelpers.roundedBg(this@MainActivity, ThemeColors.BG_RAIL, Color.parseColor("#22C55E"), 2, 12)
            val p = UiHelpers.dp(context, 20)
            setPadding(p, p, p, p)
        }
        panel.addView(UiHelpers.makeBadge(this, "LOCAL PHONE DASHBOARD (WI-FI)", Color.parseColor("#15803D"), Color.WHITE))
        panel.addView(TextView(this).apply {
            text = lanUrl
            setTextColor(Color.parseColor("#86EFAC"))
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, UiHelpers.dp(context, 8), 0, UiHelpers.dp(context, 4))
        })
        panel.addView(TextView(this).apply {
            text = "Scan with your phone on the same Wi-Fi to configure M3U / Xtream / .xml.gz EPG, sign into YouTube directly, import Kaptain Collections, or use /remote."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, UiHelpers.dp(context, 12))
            layoutParams = LinearLayout.LayoutParams(UiHelpers.dp(context, 380), ViewGroup.LayoutParams.WRAP_CONTENT)
        })

        val qrIv = ImageView(this).apply {
            val sz = UiHelpers.dp(context, 185)
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { bottomMargin = UiHelpers.dp(context, 12) }
            setBackgroundColor(Color.WHITE)
        }
        val existingQr = cachedLanQrBitmap
        if (cachedLanQrUrl == lanUrl && existingQr != null && !existingQr.isRecycled) {
            qrIv.setImageBitmap(existingQr)
        } else {
            scope.launch(Dispatchers.Default) {
                val bmp = UiHelpers.generateQrBitmap(lanUrl, 340)
                withContext(Dispatchers.Main) {
                    cachedLanQrUrl = lanUrl
                    cachedLanQrBitmap = bmp
                    qrIv.setImageBitmap(bmp)
                }
            }
        }
        panel.addView(qrIv)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val accountsBtn = Button(this).apply {
            text = "Accounts & Addons"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 14)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 8) }
            setOnClickListener {
                dialog.dismiss()
                openSettingsPage(SettingsPage.ACCOUNTS)
            }
        }
        val closeBtn = Button(this).apply {
            text = "Close"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = UiHelpers.focusableBg(context, normalColor = Color.parseColor("#15803D"))
            val h = UiHelpers.dp(context, 18)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            setOnClickListener { dialog.dismiss() }
        }
        btnRow.addView(accountsBtn)
        btnRow.addView(closeBtn)
        panel.addView(btnRow)

        dialog.setContentView(panel)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setOnDismissListener { restoreFocusTo.post { restoreFocusTo.requestFocus() } }
        dialog.show()
        closeBtn.post { closeBtn.requestFocus() }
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
        YouTubeStreamPrefetcher.cancelPendingFocus()
        PlayerRemoteBus.onRemoteSearch = null
        runCatching { unregisterReceiver(adbAddonReceiver) }
        server?.stop()
        clockJob?.cancel()
        scope.cancel()
    }

    // =========================================================================
    // Adapters & Fixed-Bounds LayoutManager (Prevents API 22 onMeasure ANR)
    // =========================================================================

    private class FixedLinearLayoutManager(context: Context) : LinearLayoutManager(context) {
        override fun isAutoMeasureEnabled(): Boolean = false
    }

    private class HomeRowsAdapter(
        private val isSidebarCheck: (View) -> Boolean,
        private val onLeftEdgeTarget: () -> View?,
        private val onFocusCard: (RowCard, View) -> Unit,
        private val onClickCard: (RowCard) -> Unit,
        private val onLongClickCard: (RowCard, View) -> Unit,
        private val onFocusFolder: (String, NuvioCollectionFolder) -> Unit,
        private val onClickFolder: (String, NuvioCollectionFolder) -> Unit
    ) : RecyclerView.Adapter<HomeRowsAdapter.RowVH>() {

        companion object {
            private const val TYPE_MEDIA = 0
            private const val TYPE_COLLECTION = 1
        }

        private var rows: List<HomeRow> = emptyList()
        private val mediaCardPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 18) }
        private val folderCardPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 14) }

        private fun rowKey(row: HomeRow): String = when (row) {
            is HomeRow.MediaRow -> "M:${row.title}"
            is HomeRow.CollectionRow -> "C:${row.collection.id}"
        }

        fun submit(newRows: List<HomeRow>) {
            val oldRows = rows
            if (oldRows.isNotEmpty() && newRows.size > oldRows.size) {
                var prefixSame = true
                for (i in oldRows.indices) {
                    if (rowKey(oldRows[i]) != rowKey(newRows[i]) || oldRows[i] != newRows[i]) {
                        prefixSame = false
                        break
                    }
                }
                if (prefixSame) {
                    rows = newRows
                    notifyItemRangeInserted(oldRows.size, newRows.size - oldRows.size)
                    return
                }
            }
            if (oldRows.size == newRows.size && oldRows.isNotEmpty()) {
                var keysMatch = true
                for (i in oldRows.indices) {
                    if (rowKey(oldRows[i]) != rowKey(newRows[i])) {
                        keysMatch = false
                        break
                    }
                }
                if (keysMatch) {
                    rows = newRows
                    for (i in oldRows.indices) {
                        if (oldRows[i] != newRows[i]) notifyItemChanged(i)
                    }
                    return
                }
            }
            rows = newRows
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is HomeRow.MediaRow -> TYPE_MEDIA
            is HomeRow.CollectionRow -> TYPE_COLLECTION
        }

        class RowVH(
            val root: LinearLayout,
            val title: TextView,
            val rv: TvSafeRecyclerView,
            val cardAdapter: HorizontalCardAdapter?,
            val folderAdapter: CollectionFolderAdapter?
        ) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val ctx = parent.context
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 13) }
            }
            val tv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(UiHelpers.dp(ctx, 4), 0, 0, UiHelpers.dp(ctx, 6))
            }
            val cardAdapter = if (viewType == TYPE_MEDIA) HorizontalCardAdapter(onFocusCard, onClickCard, onLongClickCard) else null
            val folderAdapter = if (viewType == TYPE_COLLECTION) CollectionFolderAdapter(onFocusFolder, onClickFolder) else null
            val rv = TvSafeRecyclerView(ctx).apply {
                layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
                adapter = cardAdapter ?: folderAdapter
                setRecycledViewPool(if (viewType == TYPE_MEDIA) mediaCardPool else folderCardPool)
                isSidebarView = isSidebarCheck
                onLeftEdgeTarget = this@HomeRowsAdapter.onLeftEdgeTarget
                isNestedScrollingEnabled = false
                setItemViewCacheSize(8)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            box.addView(tv)
            box.addView(rv)
            return RowVH(box, tv, rv, cardAdapter, folderAdapter)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: RowVH, position: Int) {
            when (val row = rows[position]) {
                is HomeRow.MediaRow -> {
                    holder.title.text = row.title
                    holder.cardAdapter?.submit(row.items)
                }
                is HomeRow.CollectionRow -> {
                    holder.title.text = row.collection.title
                    holder.folderAdapter?.submit(row.collection.title, row.collection.folders)
                }
            }
        }
    }

    private class CollectionFolderAdapter(
        private val onFocus: (String, NuvioCollectionFolder) -> Unit,
        private val onClick: (String, NuvioCollectionFolder) -> Unit
    ) : RecyclerView.Adapter<CollectionFolderAdapter.VH>() {

        private var collectionTitle: String = ""
        private var folders: List<NuvioCollectionFolder> = emptyList()

        fun submit(colTitle: String, items: List<NuvioCollectionFolder>) {
            collectionTitle = colTitle
            folders = items
            notifyDataSetChanged()
        }

        class VH(
            val card: FrameLayout,
            val coverIv: ImageView,
            val scrim: LinearLayout,
            val titleTv: TextView,
            val subTv: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = FrameLayout(ctx).apply {
                background = UiHelpers.focusableBg(ctx, radiusDp = 10)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 3)
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(
                    UiHelpers.dp(ctx, 196),
                    UiHelpers.dp(ctx, 106)
                ).apply { rightMargin = UiHelpers.dp(ctx, 10) }
            }
            val coverIv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#161A2B"))
                alpha = 0.72f
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val scrim = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.BOTTOM or Gravity.START
                setBackgroundColor(Color.parseColor("#7A0A0B11"))
                val pad = UiHelpers.dp(ctx, 10)
                setPadding(pad, pad, pad, pad)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val titleTv = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 10f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            scrim.addView(titleTv)
            scrim.addView(subTv)

            card.addView(coverIv)
            card.addView(scrim)
            return VH(card, coverIv, scrim, titleTv, subTv)
        }

        override fun getItemCount(): Int = folders.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val f = folders[position]
            val cleanArt = f.hideTitle && !f.coverImageUrl.isNullOrBlank()
            holder.coverIv.alpha = if (cleanArt) 1.0f else 0.72f
            holder.scrim.visibility = if (cleanArt) View.GONE else View.VISIBLE
            holder.titleTv.text = f.title
            holder.subTv.text = f.subtitle.ifBlank { "${f.sources.size} source(s)" }
            if (!f.coverImageUrl.isNullOrBlank()) {
                holder.coverIv.load(f.coverImageUrl) {
                    size(360, 200)
                    crossfade(120)
                }
            } else {
                holder.coverIv.setImageDrawable(null)
            }
            holder.card.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    onFocus(collectionTitle, f)
                    val loader = Coil.imageLoader(holder.card.context)
                    for (ahead in 1..4) {
                        val url = folders.getOrNull(position + ahead)?.coverImageUrl ?: continue
                        loader.enqueue(ImageRequest.Builder(holder.card.context).data(url).size(360, 200).build())
                    }
                }
            }
            holder.card.setOnClickListener { onClick(collectionTitle, f) }
        }
    }

    private class HorizontalCardAdapter(
        private val onFocus: (RowCard, View) -> Unit,
        private val onClick: (RowCard) -> Unit,
        private val onLongClick: (RowCard, View) -> Unit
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
            val cardW = UiHelpers.dp(ctx, 120)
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
                    UiHelpers.dp(ctx, 158)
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
                crossfade(120)
            }
            val prog = item.progress
            if (prog != null && prog.progressPercent > 0) {
                holder.progTrack.visibility = View.VISIBLE
                holder.progFill.setBackgroundColor(ThemeColors.ACCENT)
                val fullW = UiHelpers.dp(holder.card.context, 110)
                holder.progFill.layoutParams = FrameLayout.LayoutParams(
                    (fullW * prog.progressPercent / 100).coerceAtLeast(UiHelpers.dp(holder.card.context, 6)),
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            } else {
                holder.progTrack.visibility = View.GONE
            }
            holder.card.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    onFocus(item, v)
                    val loader = Coil.imageLoader(v.context)
                    for (ahead in 1..6) {
                        val url = items.getOrNull(position + ahead)?.meta?.poster ?: continue
                        loader.enqueue(ImageRequest.Builder(v.context).data(url).size(220, 330).build())
                    }
                }
            }
            holder.card.setOnClickListener { onClick(item) }
            holder.card.setOnLongClickListener { v ->
                onLongClick(item, v)
                true
            }
        }
    }

    private class PosterGridAdapter(
        private val onClick: (MetaItem) -> Unit,
        private val onFocus: (MetaItem, View) -> Unit = { _, _ -> },
        private val onLongClick: (MetaItem, View) -> Unit = { _, _ -> }
    ) : RecyclerView.Adapter<PosterGridAdapter.VH>() {

        private var items: List<MetaItem> = emptyList()

        fun submit(newItems: List<MetaItem>) {
            val oldItems = items
            if (oldItems.isNotEmpty() && newItems.size > oldItems.size) {
                var prefixSame = true
                for (i in oldItems.indices) {
                    if (oldItems[i].id != newItems[i].id) {
                        prefixSame = false
                        break
                    }
                }
                if (prefixSame) {
                    items = newItems
                    notifyItemRangeInserted(oldItems.size, newItems.size - oldItems.size)
                    return
                }
            }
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
                crossfade(120)
            }
            holder.card.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) onFocus(item, v)
            }
            holder.card.setOnClickListener { onClick(item) }
            holder.card.setOnLongClickListener { v ->
                onLongClick(item, v)
                true
            }
        }
    }

    private class LibraryListAdapter(
        private val onClick: (MetaItem) -> Unit,
        private val onFocus: (MetaItem, View) -> Unit,
        private val onLongClick: (MetaItem, View) -> Unit
    ) : RecyclerView.Adapter<LibraryListAdapter.VH>() {

        private var items: List<MetaItem> = emptyList()

        fun submit(newItems: List<MetaItem>) {
            val oldItems = items
            if (oldItems.isNotEmpty() && newItems.size > oldItems.size) {
                var prefixSame = true
                for (i in oldItems.indices) {
                    if (oldItems[i].id != newItems[i].id) {
                        prefixSame = false
                        break
                    }
                }
                if (prefixSame) {
                    items = newItems
                    notifyItemRangeInserted(oldItems.size, newItems.size - oldItems.size)
                    return
                }
            }
            items = newItems
            notifyDataSetChanged()
        }

        class VH(val row: LinearLayout, val img: ImageView, val title: TextView, val meta: TextView) :
            RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 8)
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 6) }
            }
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#141724"))
                layoutParams = LinearLayout.LayoutParams(
                    UiHelpers.dp(ctx, 44), UiHelpers.dp(ctx, 64)
                ).apply { rightMargin = UiHelpers.dp(ctx, 12) }
            }
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val meta = TextView(ctx).apply {
                setTextColor(ThemeColors.ACCENT)
                textSize = 11.5f
                setPadding(0, UiHelpers.dp(ctx, 3), 0, 0)
            }
            col.addView(title)
            col.addView(meta)
            row.addView(img)
            row.addView(col)
            return VH(row, img, title, meta)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.name
            holder.meta.text = listOf(
                when {
                    item.type.equals("anime", ignoreCase = true) -> "Anime"
                    item.type.equals("series", ignoreCase = true) -> "Series"
                    else -> "Movie"
                },
                item.releaseInfo
            ).filter { it.isNotBlank() }.joinToString("  •  ")
            holder.img.load(item.poster) {
                size(110, 165)
                crossfade(false)
            }
            holder.row.setOnFocusChangeListener { v, hasFocus -> if (hasFocus) onFocus(item, v) }
            holder.row.setOnClickListener { onClick(item) }
            holder.row.setOnLongClickListener { v ->
                onLongClick(item, v)
                true
            }
        }
    }

    private class CalendarSectionsAdapter(
        private val isSidebarCheck: (View) -> Boolean,
        private val onLeftEdgeTarget: () -> View?,
        private val onClick: (CalendarEntry) -> Unit
    ) : RecyclerView.Adapter<CalendarSectionsAdapter.SecVH>() {

        private var sections: List<CalendarSection> = emptyList()
        private val calendarCardPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 14) }

        fun submit(newSections: List<CalendarSection>) {
            val old = sections
            if (old.isNotEmpty() && newSections.size > old.size) {
                var prefixSame = true
                for (i in old.indices) {
                    if (old[i] != newSections[i]) {
                        prefixSame = false
                        break
                    }
                }
                if (prefixSame) {
                    sections = newSections
                    notifyItemRangeInserted(old.size, newSections.size - old.size)
                    return
                }
            }
            if (old.size == newSections.size && old.isNotEmpty()) {
                var titlesMatch = true
                for (i in old.indices) {
                    if (old[i].title != newSections[i].title) {
                        titlesMatch = false
                        break
                    }
                }
                if (titlesMatch) {
                    sections = newSections
                    for (i in old.indices) {
                        if (old[i] != newSections[i]) notifyItemChanged(i)
                    }
                    return
                }
            }
            sections = newSections
            notifyDataSetChanged()
        }

        class SecVH(
            val root: LinearLayout,
            val titleTv: TextView,
            val rv: TvSafeRecyclerView,
            val cardAdapter: CalendarCardsAdapter
        ) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SecVH {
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
            val cardAdapter = CalendarCardsAdapter(onClick)
            val rv = TvSafeRecyclerView(ctx).apply {
                layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
                adapter = cardAdapter
                setRecycledViewPool(calendarCardPool)
                isSidebarView = isSidebarCheck
                onLeftEdgeTarget = this@CalendarSectionsAdapter.onLeftEdgeTarget
                isNestedScrollingEnabled = false
                setItemViewCacheSize(3)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            box.addView(tv)
            box.addView(rv)
            return SecVH(box, tv, rv, cardAdapter)
        }

        override fun getItemCount(): Int = sections.size

        override fun onBindViewHolder(holder: SecVH, position: Int) {
            val sec = sections[position]
            holder.titleTv.text = sec.title
            holder.cardAdapter.submit(sec.entries)
        }
    }

    private class CalendarCardsAdapter(
        private val onClick: (CalendarEntry) -> Unit
    ) : RecyclerView.Adapter<CalendarCardsAdapter.CardVH>() {

        private var items: List<CalendarEntry> = emptyList()

        fun submit(newItems: List<CalendarEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        class CardVH(
            val card: LinearLayout,
            val poster: ImageView,
            val badge: TextView,
            val epTag: TextView,
            val showTitle: TextView,
            val epTitle: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 6)
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(
                    UiHelpers.dp(ctx, 142), ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiHelpers.dp(ctx, 10) }
            }

            val posterBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, UiHelpers.dp(ctx, 168)
                )
            }
            val poster = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#141724"))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val badge = TextView(ctx).apply {
                textSize = 9.5f
                typeface = Typeface.DEFAULT_BOLD
                background = UiHelpers.roundedBg(ctx, Color.parseColor("#CC262B3E"), radiusDp = 4)
                val h = UiHelpers.dp(ctx, 6)
                val v = UiHelpers.dp(ctx, 2)
                setPadding(h, v, h, v)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply {
                    leftMargin = UiHelpers.dp(ctx, 5)
                    topMargin = UiHelpers.dp(ctx, 5)
                }
            }
            val epTag = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                textSize = 9.5f
                typeface = Typeface.DEFAULT_BOLD
                background = UiHelpers.roundedBg(ctx, Color.parseColor("#CC0A0B11"), radiusDp = 4)
                val h = UiHelpers.dp(ctx, 5)
                val v = UiHelpers.dp(ctx, 2)
                setPadding(h, v, h, v)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END
                ).apply {
                    rightMargin = UiHelpers.dp(ctx, 5)
                    bottomMargin = UiHelpers.dp(ctx, 5)
                }
            }
            posterBox.addView(poster)
            posterBox.addView(badge)
            posterBox.addView(epTag)

            val showTitle = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(UiHelpers.dp(ctx, 2), UiHelpers.dp(ctx, 6), UiHelpers.dp(ctx, 2), 0)
            }
            val epTitle = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(UiHelpers.dp(ctx, 2), UiHelpers.dp(ctx, 2), UiHelpers.dp(ctx, 2), 0)
            }

            card.addView(posterBox)
            card.addView(showTitle)
            card.addView(epTitle)
            return CardVH(card, poster, badge, epTag, showTitle, epTitle)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: CardVH, position: Int) {
            val e = items[position]
            holder.badge.text = e.badgeText
            holder.badge.setTextColor(if (e.isUpcoming) ThemeColors.BADGE_GOOD_TEXT else ThemeColors.TEXT_PRIMARY)
            (holder.badge.background as? GradientDrawable)?.setColor(
                if (e.isUpcoming) ThemeColors.BADGE_GOOD else Color.parseColor("#CC262B3E")
            )
            holder.epTag.text = "S${e.episode.season}E${e.episode.episode}"
            holder.showTitle.text = e.show.name
            holder.epTitle.text = "${e.dateText} • ${e.episode.title}"
            holder.poster.load(e.show.poster) {
                size(220, 330)
                crossfade(false)
            }
            holder.card.setOnClickListener { onClick(e) }
        }
    }

    private class LiveChannelAdapter(
        private val onClick: (Int) -> Unit,
        private val onFocus: (LiveChannel, Int) -> Unit,
        private val onLongClick: (LiveChannel, Int) -> Unit
    ) : RecyclerView.Adapter<LiveChannelAdapter.VH>() {

        private var items: List<LiveChannel> = emptyList()
        private var favorites: Set<String> = emptySet()

        fun submit(newItems: List<LiveChannel>, favKeys: Set<String>) {
            val oldItems = items
            if (oldItems.isNotEmpty() && newItems.size > oldItems.size && favKeys == favorites) {
                var prefixSame = true
                for (i in oldItems.indices) {
                    if (oldItems[i].channelKey != newItems[i].channelKey) {
                        prefixSame = false
                        break
                    }
                }
                if (prefixSame) {
                    items = newItems
                    notifyItemRangeInserted(oldItems.size, newItems.size - oldItems.size)
                    return
                }
            }
            items = newItems
            favorites = favKeys
            notifyDataSetChanged()
        }

        fun updateFavorites(favKeys: Set<String>, changedPos: Int) {
            favorites = favKeys
            if (changedPos in items.indices) notifyItemChanged(changedPos)
            else notifyDataSetChanged()
        }

        class VH(
            val row: LinearLayout,
            val logoIv: ImageView,
            val starTv: TextView,
            val nameTv: TextView,
            val epgTv: TextView,
            val groupTv: TextView
        ) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 10)
                setPadding(p, UiHelpers.dp(ctx, 8), p, UiHelpers.dp(ctx, 8))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 6) }
            }
            val logoIv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.parseColor("#131622"))
                layoutParams = LinearLayout.LayoutParams(
                    UiHelpers.dp(ctx, 40),
                    UiHelpers.dp(ctx, 28)
                ).apply { rightMargin = UiHelpers.dp(ctx, 10) }
            }
            val starTv = TextView(ctx).apply {
                text = "★"
                setTextColor(ThemeColors.BADGE_WARN_TEXT)
                textSize = 13f
                visibility = View.GONE
                setPadding(0, 0, UiHelpers.dp(ctx, 6), 0)
            }
            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameTv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val epgTv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                visibility = View.GONE
            }
            textCol.addView(nameTv)
            textCol.addView(epgTv)

            val groupTv = TextView(ctx).apply {
                setTextColor(ThemeColors.ACCENT)
                textSize = 11f
                setPadding(UiHelpers.dp(ctx, 10), 0, 0, 0)
            }
            row.addView(logoIv)
            row.addView(starTv)
            row.addView(textCol)
            row.addView(groupTv)
            return VH(row, logoIv, starTv, nameTv, epgTv, groupTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = items[position]
            holder.nameTv.text = ch.name
            holder.groupTv.text = ch.group
            holder.starTv.visibility = if (ch.channelKey in favorites) View.VISIBLE else View.GONE

            val nn = LiveTvEngine.getNowNext(ch)
            val epgLine = buildList {
                nn.now?.let { add("Now (${it.timeWindow()}): ${it.title}") }
                nn.next?.let { add("Next: ${it.title}") }
            }.joinToString("  •  ")
            if (epgLine.isNotBlank()) {
                holder.epgTv.text = epgLine
                holder.epgTv.visibility = View.VISIBLE
            } else {
                holder.epgTv.visibility = View.GONE
            }

            if (!ch.logo.isNullOrBlank()) {
                holder.logoIv.visibility = View.VISIBLE
                holder.logoIv.load(ch.logo) {
                    size(96, 64)
                    crossfade(false)
                }
            } else {
                holder.logoIv.setImageDrawable(null)
                holder.logoIv.visibility = View.GONE
            }

            holder.row.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) onFocus(ch, position) }
            holder.row.setOnClickListener { onClick(position) }
            holder.row.setOnLongClickListener {
                onLongClick(ch, position)
                true
            }
        }
    }

    private class YouTubeGridAdapter(
        private val onFocus: (YouTubeVideoItem) -> Unit,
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
            (holder.durBadge.background as? GradientDrawable)?.setColor(
                if (item.isLive) ThemeColors.DANGER else Color.parseColor("#CC0B0C12")
            )
            holder.thumb.load(item.thumbnailUrl) {
                size(320, 180)
                crossfade(120)
            }
            holder.card.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) onFocus(item)
            }
            holder.card.setOnClickListener { onClick(item) }
        }
    }
}
