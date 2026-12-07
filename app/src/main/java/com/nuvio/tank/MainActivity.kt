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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class Section(val label: String) {
        HOME("Home"),
        MOVIES("Movies"),
        SERIES("Series"),
        SEARCH("Search"),
        LIBRARY("Library"),
        ADDONS("Addons"),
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

        // Left Navigation Rail
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ThemeColors.BG_RAIL)
            val padH = UiHelpers.dp(context, 12)
            val padV = UiHelpers.dp(context, 18)
            setPadding(padH, padV, padH, padV)
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(context, 154),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val brand = TextView(this).apply {
            text = "NUVIO"
            setTextColor(ThemeColors.ACCENT)
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(UiHelpers.dp(context, 10), 0, 0, UiHelpers.dp(context, 2))
        }
        val subBrand = TextView(this).apply {
            text = "TANK EDITION"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 9.5f
            setPadding(UiHelpers.dp(context, 10), 0, 0, UiHelpers.dp(context, 18))
        }
        rail.addView(brand)
        rail.addView(subBrand)

        Section.values().forEach { section ->
            val btn = Button(this).apply {
                text = section.label
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 13.5f
                isFocusable = true
                val h = UiHelpers.dp(context, 12)
                val v = UiHelpers.dp(context, 9)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(context, 6) }
                setOnClickListener { switchSection(section) }
            }
            navButtons[section] = btn
            rail.addView(btn)
        }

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

        root.addView(rail)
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
        // Silently refresh manifests on startup so migrated addons expose catalogs/subtitles
        scope.launch(Dispatchers.IO) { TankStorage.refreshAddonManifests(this@MainActivity) }

        switchSection(Section.HOME)
        navButtons[Section.HOME]?.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        // Refresh Home or Library when returning from Detail/Player so Continue Watching updates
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
            Section.SEARCH -> renderSearch()
            Section.LIBRARY -> renderLibrary()
            Section.ADDONS -> renderAddons()
            Section.SETTINGS -> renderSettings()
        }
    }

    // =========================================================================
    // HOME: Hero Bar + Horizontal Carousels (Continue Watching, Library, Popular, Custom)
    // =========================================================================

    private data class HomeRow(
        val title: String,
        val items: List<RowCard>
    )

    private data class RowCard(
        val meta: MetaItem,
        val progress: WatchProgress? = null
    )

    private fun renderHome() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(context, 18)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        // Compact Hero Info Strip (lightweight text-first banner for 1 GB RAM smoothness)
        val heroBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiHelpers.roundedBg(
                context,
                ThemeColors.BG_SURFACE,
                ThemeColors.BORDER_NORMAL,
                strokeDp = 1,
                radiusDp = 10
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

            // 1. Continue Watching (instant local read)
            val cw = TankStorage.getContinueWatching(this@MainActivity)
                .filterNot { it.isCompleted }
            if (cw.isNotEmpty()) {
                rows.add(
                    HomeRow(
                        "Continue Watching",
                        cw.map { w ->
                            RowCard(
                                meta = MetaItem(w.contentId, w.type, w.name, w.poster),
                                progress = w
                            )
                        }
                    )
                )
            }

            // 2. My Library (instant local read)
            val lib = TankStorage.getLibrary(this@MainActivity)
            if (lib.isNotEmpty()) {
                rows.add(
                    HomeRow(
                        "My Library",
                        lib.map { l ->
                            RowCard(MetaItem(l.id, l.type, l.name, l.poster, releaseInfo = l.releaseInfo))
                        }
                    )
                )
            }

            if (rows.isNotEmpty()) rowsAdapter.submit(rows.toList())

            // 3. Popular Movies & Series concurrently
            val moviesDef = async { AddonEngine.fetchCatalog("movie") }
            val seriesDef = async { AddonEngine.fetchCatalog("series") }
            val movies = moviesDef.await().take(20)
            val series = seriesDef.await().take(20)

            if (movies.isNotEmpty()) {
                rows.add(HomeRow("Popular Movies", movies.map { RowCard(it) }))
            }
            if (series.isNotEmpty()) {
                rows.add(HomeRow("Popular Series", series.map { RowCard(it) }))
            }

            // 4. Up to 2 Custom Addon Catalogs (e.g. from AIOStreams / MDBList / Trakt)
            val customCatalogs = TankStorage.getAddons(this@MainActivity)
                .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA }
                .flatMap { addon -> addon.catalogs.map { addon to it } }
                .take(2)

            customCatalogs.forEach { (addon, cat) ->
                val items = AddonEngine.fetchCatalog(cat.type, cat.id, addon.baseUrl).take(18)
                if (items.isNotEmpty()) {
                    rows.add(HomeRow("${cat.name} (${addon.name})", items.map { RowCard(it) }))
                }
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
    // SEARCH: Combined Movies + Series Search
    // =========================================================================

    private fun renderSearch() {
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
            background = UiHelpers.focusableBg(context)
            val p = UiHelpers.dp(context, 10)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = UiHelpers.dp(context, 10) }
        }

        val statusTv = TextView(this).apply {
            text = "Enter a title and press Go."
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
                text = "Your library is empty.\nOpen any movie or series and select \"+ Add to Library\" to save it here."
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
    // ADDONS: QR Code Phone Setup + Installed Addons Manager
    // =========================================================================

    private fun renderAddons() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val pad = UiHelpers.dp(context, 20)
            setPadding(pad, UiHelpers.dp(context, 16), pad, pad)
        }

        val url = "http://$serverIp:8765"

        // Left Card: QR Code + IP + Manual Add
        val leftCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiHelpers.roundedBg(
                context, ThemeColors.BG_SURFACE, ThemeColors.BORDER_NORMAL, strokeDp = 1, radiusDp = 12
            )
            val p = UiHelpers.dp(context, 16)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(context, 250),
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { rightMargin = UiHelpers.dp(context, 18) }
        }

        val qrHeading = TextView(this).apply {
            text = "Phone Setup"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }
        val qrSub = TextView(this).apply {
            text = "Scan on the same Wi-Fi to paste AIOStreams, Torrentio, or TorBox manifests"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 4), 0, UiHelpers.dp(context, 12))
        }

        val qrImage = ImageView(this).apply {
            val sz = UiHelpers.dp(context, 165)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setBackgroundColor(Color.WHITE)
            setImageBitmap(UiHelpers.generateQrBitmap(url, 360))
        }

        val urlTv = TextView(this).apply {
            text = url
            setTextColor(ThemeColors.ACCENT)
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 10), 0, UiHelpers.dp(context, 4))
        }

        val statusTv = TextView(this).apply {
            text = serverStatus
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, UiHelpers.dp(context, 14))
        }

        val manualBtn = Button(this).apply {
            text = "+ Add Manifest URL"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12.5f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 14)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            setOnClickListener { showManualAddonDialog() }
        }

        leftCard.addView(qrHeading)
        leftCard.addView(qrSub)
        leftCard.addView(qrImage)
        leftCard.addView(urlTv)
        leftCard.addView(statusTv)
        leftCard.addView(manualBtn)

        // Right Column: Installed Addons List
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        val addons = TankStorage.getAddons(this)
        val listHeader = TextView(this).apply {
            text = "Installed Addons (${addons.size})"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 10))
        }
        rightCol.addView(listHeader)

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
                val p = UiHelpers.dp(context, 12)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(context, 8) }
            }

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { rightMargin = UiHelpers.dp(context, 10) }
            }
            val nameTv = TextView(this).apply {
                text = addon.name
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            }
            val caps = buildList {
                if (addon.hasStreams) add("Streams")
                if (addon.hasSubtitles) add("Subtitles")
                if (addon.catalogs.isNotEmpty()) add("${addon.catalogs.size} Catalogs")
            }.joinToString(" • ").ifBlank { "Catalog / Metadata" }
            val capTv = TextView(this).apply {
                text = caps
                setTextColor(ThemeColors.ACCENT)
                textSize = 11f
            }
            val uTv = TextView(this).apply {
                text = addon.manifestUrl
                setTextColor(ThemeColors.TEXT_SECONDARY)
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            info.addView(nameTv)
            info.addView(capTv)
            info.addView(uTv)
            row.addView(info)

            if (addon.manifestUrl != TankStorage.DEFAULT_CINEMETA) {
                val rmBtn = Button(this).apply {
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
                }
                row.addView(rmBtn)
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
    // SETTINGS: Playback, Subtitles, Hardware Tuning & Device Info
    // =========================================================================

    private fun renderSettings() {
        val scroll = ScrollView(this).apply {
            val pad = UiHelpers.dp(context, 20)
            setPadding(pad, UiHelpers.dp(context, 16), pad, pad)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val header = TextView(this).apply {
            text = "Settings"
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 12))
        }
        col.addView(header)

        val s = TankStorage.getSettings(this)

        fun addSettingRow(title: String, subtitle: String, value: String, onClick: () -> Unit) {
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
                setOnClickListener {
                    onClick()
                    renderSettings()
                }
            }
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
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
            val valTv = TextView(this).apply {
                text = value
                setTextColor(ThemeColors.ACCENT)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            }
            row.addView(left)
            row.addView(valTv)
            col.addView(row)
        }

        addSettingRow(
            "Playback Engine",
            "Internal ExoPlayer supports remote volume & clean subtitles; External opens VLC/MX",
            if (s.useExternalPlayer) "External Player" else "Internal ExoPlayer"
        ) { TankStorage.updateSettings(this) { it.copy(useExternalPlayer = !it.useExternalPlayer) } }

        addSettingRow(
            "Hardware-Aware Stream Sorting",
            "Ranks Fire Stick-friendly 1080p/720p H.264 streams above 4K/10-bit HEVC",
            if (s.hardwareAwareSort) "ON" else "OFF"
        ) { TankStorage.updateSettings(this) { it.copy(hardwareAwareSort = !it.hardwareAwareSort) } }

        addSettingRow(
            "Auto-Failover on Decode Error",
            "Automatically tries the next compatible stream if hardware decoding fails",
            if (s.autoFailover) "ON" else "OFF"
        ) { TankStorage.updateSettings(this) { it.copy(autoFailover = !it.autoFailover) } }

        val sizeLabel = when (s.subtitleSizeSp.toInt()) {
            18 -> "Small (18sp)"
            21 -> "Medium (21sp)"
            25 -> "Large (25sp)"
            else -> "XL (29sp)"
        }
        addSettingRow(
            "Subtitle Size",
            "Adjusts clean overlay caption size in ExoPlayer",
            sizeLabel
        ) {
            val next = when (s.subtitleSizeSp.toInt()) {
                18 -> 21f
                21 -> 25f
                25 -> 29f
                else -> 18f
            }
            TankStorage.updateSettings(this) { it.copy(subtitleSizeSp = next) }
        }

        addSettingRow(
            "Subtitle Color",
            "Toggle between crisp white and cinema yellow captions",
            if (s.subtitleYellow) "Cinema Yellow" else "Crisp White"
        ) { TankStorage.updateSettings(this) { it.copy(subtitleYellow = !it.subtitleYellow) } }

        val edgeLabel = when (s.subtitleEdgeStyle) {
            0 -> "Crisp Outline (No Box)"
            1 -> "Drop Shadow (No Box)"
            else -> "Subtle Translucent Box"
        }
        addSettingRow(
            "Subtitle Style",
            "Removes the clunky solid black background box",
            edgeLabel
        ) { TankStorage.updateSettings(this) { it.copy(subtitleEdgeStyle = (it.subtitleEdgeStyle + 1) % 3) } }

        addSettingRow(
            "Night Mode (Softer Audio)",
            "Caps software boost and lowers loud peaks for late-night viewing",
            if (s.nightMode) "ON" else "OFF"
        ) { TankStorage.updateSettings(this) { it.copy(nightMode = !it.nightMode) } }

        addSettingRow(
            "Clear Poster Image Cache",
            "Frees RAM if the stick feels sluggish after long browsing sessions",
            "Run"
        ) {
            Coil.imageLoader(this).memoryCache?.clear()
            Toast.makeText(this, "Image cache cleared", Toast.LENGTH_SHORT).show()
        }

        // Device Diagnostics Footer
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val availMb = mi.availMem / (1024 * 1024)
        val totalMb = mi.totalMem / (1024 * 1024)

        col.addView(TextView(this).apply {
            text = "Device: ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • RAM: ${availMb}MB free / ${totalMb}MB total • Nuvio Tank v0.2"
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11f
            setPadding(UiHelpers.dp(context, 4), UiHelpers.dp(context, 12), 0, 0)
        })

        scroll.addView(col)
        contentHost.addView(scroll)
    }

    // =========================================================================
    // Helpers: Detail Navigation, Config Server, Manual Addon Dialog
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

    // =========================================================================
    // Adapters: Home Horizontal Rows & Browse 5-Col Grid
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

        class RowVH(val root: LinearLayout, val title: TextView, val rv: RecyclerView) :
            RecyclerView.ViewHolder(root)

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
            val rv = RecyclerView(ctx).apply {
                layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
                isNestedScrollingEnabled = false
                setItemViewCacheSize(8)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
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
}
