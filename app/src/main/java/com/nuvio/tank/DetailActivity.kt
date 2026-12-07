package com.nuvio.tank

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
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
    private lateinit var id: String

    private lateinit var titleTv: TextView
    private lateinit var descTv: TextView
    private lateinit var posterIv: ImageView
    private lateinit var seasonBtn: Button
    private lateinit var episodeRecycler: RecyclerView
    private lateinit var streamStatusTv: TextView
    private lateinit var streamRecycler: RecyclerView

    private var allEpisodes: List<EpisodeItem> = emptyList()
    private var seasons: List<Int> = emptyList()
    private var seasonIdx = 0

    private val episodeAdapter = SimpleListAdapter<EpisodeItem>(
        label = { "S${it.season}E${it.episode} • ${it.title}" },
        onClick = { ep -> loadStreams(ep.id, "S${ep.season}E${ep.episode} ${ep.title}") }
    )

    private val streamAdapter = SimpleListAdapter<StreamItem>(
        label = { "[${it.addonName}] ${it.title}" },
        onClick = { stream -> playStream(stream) }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        type = intent.getStringExtra("type") ?: "movie"
        id = intent.getStringExtra("id") ?: ""
        val initialName = intent.getStringExtra("name") ?: "Details"
        val initialPoster = intent.getStringExtra("poster")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0E0E14"))
            val p = UiHelpers.dp(context, 20)
            setPadding(p, p, p, p)
        }

        // Left Column: Poster, Info, Episodes (if series)
        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.45f)
                .apply { rightMargin = UiHelpers.dp(context, 16) }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        posterIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(UiHelpers.dp(context, 100), UiHelpers.dp(context, 150))
                .apply { rightMargin = UiHelpers.dp(context, 12) }
            load(initialPoster) { size(240, 360) }
        }

        val metaTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        titleTv = TextView(this).apply {
            text = initialName
            setTextColor(Color.WHITE)
            textSize = 20f
        }
        descTv = TextView(this).apply {
            text = "Loading details..."
            setTextColor(Color.parseColor("#BBBBCC"))
            textSize = 12f
            maxLines = 6
            setPadding(0, UiHelpers.dp(context, 6), 0, 0)
        }
        metaTextCol.addView(titleTv)
        metaTextCol.addView(descTv)

        headerRow.addView(posterIv)
        headerRow.addView(metaTextCol)
        leftCol.addView(headerRow)

        seasonBtn = Button(this).apply {
            text = "Season 1"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = UiHelpers.focusableBg(context)
            isFocusable = true
            visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiHelpers.dp(context, 12)
                bottomMargin = UiHelpers.dp(context, 8)
            }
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
            visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        leftCol.addView(episodeRecycler)

        // Right Column: Streams List
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.55f)
        }

        streamStatusTv = TextView(this).apply {
            text = "Streams"
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 15f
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

    private fun loadDetails() {
        scope.launch {
            val detail = AddonEngine.fetchMeta(type, id)
            if (detail != null) {
                titleTv.text = "${detail.meta.name} ${detail.meta.releaseInfo}".trim()
                descTv.text = detail.meta.description.ifBlank { "No synopsis available." }
                detail.meta.poster?.let { posterIv.load(it) { size(240, 360) } }

                if (type == "series" && detail.episodes.isNotEmpty()) {
                    allEpisodes = detail.episodes
                    seasons = allEpisodes.map { it.season }.distinct().sorted()
                    seasonIdx = 0
                    seasonBtn.visibility = android.view.View.VISIBLE
                    episodeRecycler.visibility = android.view.View.VISIBLE
                    renderSeason()
                    streamStatusTv.text = "Select an episode on the left to load streams"
                } else {
                    loadStreams(id, detail.meta.name)
                }
            } else {
                descTv.text = "Could not load metadata."
                if (type == "movie") loadStreams(id, titleTv.text.toString())
            }
        }
    }

    private fun renderSeason() {
        val s = seasons[seasonIdx]
        seasonBtn.text = "Season $s (Press OK to switch)"
        episodeAdapter.submit(allEpisodes.filter { it.season == s })
    }

    private fun loadStreams(videoId: String, label: String) {
        val addons = AddonStore.getAddons(this).filterNot { it.manifestUrl == AddonStore.DEFAULT_CINEMETA }
        if (addons.isEmpty()) {
            streamStatusTv.text = "No stream addons installed! Open http://${UiHelpers.getLocalIpAddress()}:8765 on your phone."
            return
        }
        streamStatusTv.text = "Fetching streams for $label..."
        streamAdapter.submit(emptyList())

        scope.launch {
            val streams = AddonEngine.fetchStreams(this@DetailActivity, type, videoId)
            streamAdapter.submit(streams)
            streamStatusTv.text = if (streams.isEmpty()) {
                "No streams returned by installed addons."
            } else {
                "${streams.size} streams found for $label"
            }
            if (streams.isNotEmpty()) streamRecycler.requestFocus()
        }
    }

    private fun playStream(stream: StreamItem) {
        val targetUrl = stream.url ?: stream.externalUrl
        if (targetUrl.isNullOrBlank()) {
            Toast.makeText(
                this,
                "P2P torrent streams aren't supported on Fire OS 5. Use a debrid/HTTP stream addon (TorBox, RD, AIOStreams).",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (AddonStore.useExternalPlayer(this)) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(targetUrl), "video/*")
                putExtra("title", titleTv.text.toString())
            }
            runCatching { startActivity(intent) }.onFailure {
                Toast.makeText(this, "No external video player (e.g. VLC) installed", Toast.LENGTH_LONG).show()
            }
        } else {
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra("url", targetUrl)
                    .putExtra("headers", HashMap(stream.headers))
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private class SimpleListAdapter<T>(
        private val label: (T) -> String,
        private val onClick: (T) -> Unit
    ) : RecyclerView.Adapter<SimpleListAdapter.VH>() {

        private var items: List<T> = emptyList()
        fun submit(newItems: List<T>) {
            items = newItems
            notifyDataSetChanged()
        }

        class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val tv = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                background = UiHelpers.focusableBg(ctx)
                isFocusable = true
                val p = UiHelpers.dp(ctx, 10)
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(ctx, 6) }
            }
            return VH(tv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tv.text = label(item)
            holder.tv.setOnClickListener { onClick(item) }
        }
    }
}