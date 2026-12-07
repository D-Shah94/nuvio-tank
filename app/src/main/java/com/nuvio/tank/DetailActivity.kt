package com.nuvio.tank

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DetailActivity : AppCompatActivity() {

    private val scope = MainScope()
    private lateinit var type: String
    private lateinit var contentId: String
    private var contentName: String = ""
    private var contentPoster: String? = null
    private var contentRelease: String = ""

    private lateinit var titleTv: TextView
    private lateinit var metaBadgesRow: LinearLayout
    private lateinit var descTv: TextView
    private lateinit var posterIv: ImageView
    private lateinit var quickPlayBtn: Button
    private lateinit var libraryBtn: Button
    private lateinit var seasonBtn: Button
    private lateinit var episodeRecycler: RecyclerView
    private lateinit var streamStatusTv: TextView
    private lateinit var streamRecycler: RecyclerView

    private var allEpisodes: List<EpisodeItem> = emptyList()
    private var seasons: List<Int> = emptyList()
    private var seasonIdx = 0
    private var currentStreams: List<StreamItem> = emptyList()
    private var selectedVideoId: String = ""
    private var selectedEpisode: EpisodeItem? = null
    private var epProgressMap: Map<String, WatchProgress> = emptyMap()

    private val episodeAdapter = EpisodeAdapter { ep ->
        selectedEpisode = ep
        selectedVideoId = ep.id
        loadStreams(ep.id, "S${ep.season}E${ep.episode} • ${ep.title}")
    }

    private val streamAdapter = StreamAdapter { index ->
        launchStream(index)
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

        // Left Column: Poster, Metadata, Actions, Episodes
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
                bottomMargin = UiHelpers.dp(context, 6)
            }
        }

        descTv = TextView(this).apply {
            text = "Loading details..."
            setTextColor(ThemeColors.TEXT_SECONDARY)
            textSize = 11.5f
            maxLines = 5
            ellipsize = TextUtils.TruncateAt.END
        }

        metaCol.addView(titleTv)
        metaCol.addView(metaBadgesRow)
        metaCol.addView(descTv)

        headerRow.addView(posterIv)
        headerRow.addView(metaCol)
        leftCol.addView(headerRow)

        // Action Buttons Row
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiHelpers.dp(context, 12)
                bottomMargin = UiHelpers.dp(context, 10)
            }
        }

        quickPlayBtn = Button(this).apply {
            text = "Play Best Stream"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12.5f
            background = UiHelpers.focusableBg(context, normalColor = ThemeColors.ACCENT_DIM)
            val h = UiHelpers.dp(context, 14)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 10) }
            setOnClickListener {
                if (currentStreams.isNotEmpty()) launchStream(0)
                else Toast.makeText(this@DetailActivity, "Select an episode or wait for streams", Toast.LENGTH_SHORT).show()
            }
        }

        libraryBtn = Button(this).apply {
            text = if (TankStorage.isInLibrary(this@DetailActivity, contentId)) "✓ In Library" else "+ Library"
            isAllCaps = false
            setTextColor(ThemeColors.TEXT_PRIMARY)
            textSize = 12.5f
            background = UiHelpers.focusableBg(context)
            val h = UiHelpers.dp(context, 14)
            val v = UiHelpers.dp(context, 8)
            setPadding(h, v, h, v)
            setOnClickListener {
                val added = TankStorage.toggleLibrary(
                    this@DetailActivity,
                    LibraryEntry(contentId, type, contentName, contentPoster, contentRelease)
                )
                text = if (added) "✓ In Library" else "+ Library"
                Toast.makeText(
                    this@DetailActivity,
                    if (added) "Added to Library" else "Removed from Library",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        actionRow.addView(quickPlayBtn)
        actionRow.addView(libraryBtn)
        leftCol.addView(actionRow)

        // Seasons & Episodes (for Series)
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
            ).apply { bottomMargin = UiHelpers.dp(context, 8) }
            setOnClickListener {
                if (seasons.isNotEmpty()) {
                    seasonIdx = (seasonIdx + 1) % seasons.size
                    renderSeason()
                }
            }
        }
        leftCol.addView(seasonBtn)

        episodeRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity)
            adapter = episodeAdapter
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        leftCol.addView(episodeRecycler)

        // Right Column: Streams
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.54f)
        }

        streamStatusTv = TextView(this).apply {
            text = "Streams"
            setTextColor(ThemeColors.ACCENT)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        }

        streamRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity)
            adapter = streamAdapter
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        rightCol.addView(streamStatusTv)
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

    private fun updateQuickPlayLabel() {
        val saved = TankStorage.getProgressForContent(this, contentId)
        quickPlayBtn.text = when {
            saved != null && !saved.isCompleted && saved.season > 0 ->
                "Resume S${saved.season}E${saved.episode}"
            saved != null && !saved.isCompleted ->
                "Resume (${UiHelpers.formatDurationMs(saved.positionMs)})"
            else -> "Play Best Stream"
        }
    }

    private fun loadDetails() {
        epProgressMap = TankStorage.getProgressMapForContent(this, contentId)
        updateQuickPlayLabel()

        scope.launch {
            val detail = AddonEngine.fetchMeta(type, contentId)
            if (detail != null) {
                contentName = detail.meta.name
                contentRelease = detail.meta.releaseInfo
                detail.meta.poster?.let {
                    contentPoster = it
                    posterIv.load(it) { size(220, 330) }
                }
                titleTv.text = detail.meta.name
                descTv.text = detail.meta.description.ifBlank { "No synopsis available." }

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

                if (type == "series" && detail.episodes.isNotEmpty()) {
                    allEpisodes = detail.episodes
                    seasons = allEpisodes.map { it.season }.distinct().sorted()

                    // Jump straight to the user's last-watched season/episode if present
                    val saved = TankStorage.getProgressForContent(this@DetailActivity, contentId)
                    val resumeEp = saved?.let { w -> allEpisodes.firstOrNull { it.id == w.videoId } }
                        ?: allEpisodes.first()
                    seasonIdx = seasons.indexOf(resumeEp.season).coerceAtLeast(0)

                    seasonBtn.visibility = View.VISIBLE
                    episodeRecycler.visibility = View.VISIBLE
                    renderSeason()

                    selectedEpisode = resumeEp
                    selectedVideoId = resumeEp.id
                    loadStreams(resumeEp.id, "S${resumeEp.season}E${resumeEp.episode} • ${resumeEp.title}")
                } else {
                    loadStreams(contentId, detail.meta.name)
                }
            } else {
                descTv.text = "Could not load metadata."
                if (type == "movie") loadStreams(contentId, contentName)
            }
        }
    }

    private fun renderSeason() {
        val s = seasons[seasonIdx]
        seasonBtn.text = "Season $s of ${seasons.size}  ▾"
        episodeAdapter.submit(allEpisodes.filter { it.season == s }, epProgressMap)
    }

    private fun loadStreams(videoId: String, label: String) {
        val addons = TankStorage.getAddons(this)
            .filter { it.manifestUrl != TankStorage.DEFAULT_CINEMETA && it.hasStreams }
        if (addons.isEmpty()) {
            streamStatusTv.text = "No stream addons installed — go to Addons in the left menu."
            return
        }
        streamStatusTv.text = "Fetching streams for $label..."
        currentStreams = emptyList()
        streamAdapter.submit(emptyList())

        scope.launch {
            val streams = AddonEngine.fetchStreams(this@DetailActivity, type, videoId)
            currentStreams = streams
            streamAdapter.submit(streams)
            streamStatusTv.text = if (streams.isEmpty()) {
                "No streams returned for $label."
            } else {
                val friendlyCount = streams.count { it.tankFriendly }
                "${streams.size} streams ($friendlyCount Fire Stick friendly) • $label"
            }
            if (streams.isNotEmpty()) streamRecycler.requestFocus()
        }
    }

    private fun launchStream(index: Int) {
        val stream = currentStreams.getOrNull(index) ?: return
        val targetUrl = stream.url ?: stream.externalUrl
        if (targetUrl.isNullOrBlank()) {
            Toast.makeText(
                this,
                "P2P torrent streams aren't supported. Use HTTP/Debrid streams (AIOStreams, TorBox, RD).",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val settings = TankStorage.getSettings(this)
        if (settings.useExternalPlayer) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(targetUrl), "video/*")
                putExtra("title", contentName)
            }
            runCatching { startActivity(intent) }.onFailure {
                Toast.makeText(this, "No external video player (e.g. VLC) installed", Toast.LENGTH_LONG).show()
            }
            return
        }

        val savedPos = if (type == "series") {
            epProgressMap[selectedVideoId]?.takeUnless { it.isCompleted }?.positionMs ?: 0L
        } else {
            TankStorage.getProgressForContent(this, contentId)?.takeUnless { it.isCompleted }?.positionMs ?: 0L
        }

        val ep = selectedEpisode
        val displayTitle = if (ep != null) "$contentName — S${ep.season}E${ep.episode}: ${ep.title}" else contentName

        startActivity(
            Intent(this, PlayerActivity::class.java)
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
                .putExtra("streamIndex", index)
                .putExtra("streamsJson", AddonEngine.serializeStreams(currentStreams))
                .putExtra("episodesJson", AddonEngine.serializeEpisodes(allEpisodes))
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private class EpisodeAdapter(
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

        class VH(val card: LinearLayout, val badgeRow: LinearLayout, val titleTv: TextView) :
            RecyclerView.ViewHolder(card)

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
            val titleTv = TextView(ctx).apply {
                setTextColor(ThemeColors.TEXT_PRIMARY)
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(badgeRow)
            card.addView(titleTv)
            return VH(card, badgeRow, titleTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = items[position]
            val ctx = holder.card.context
            holder.badgeRow.removeAllViews()

            fun addTag(label: String, bg: Int, fg: Int) {
                if (label.isBlank()) return
                val tv = UiHelpers.makeBadge(ctx, label, bg, fg).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = UiHelpers.dp(ctx, 5) }
                }
                holder.badgeRow.addView(tv)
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
            addTag(s.resolution, ThemeColors.BADGE_INFO, ThemeColors.BADGE_INFO_TEXT)
            addTag(s.codec, ThemeColors.BG_RAIL, ThemeColors.TEXT_PRIMARY)
            addTag(s.audio, ThemeColors.BG_RAIL, ThemeColors.TEXT_SECONDARY)
            addTag(s.sizeText, ThemeColors.BG_RAIL, ThemeColors.ACCENT)

            holder.titleTv.text = "[${s.addonName}] ${s.title}"
            holder.card.setOnClickListener { onClick(position) }
        }
    }
}
