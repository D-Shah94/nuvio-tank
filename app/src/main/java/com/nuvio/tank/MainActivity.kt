package com.nuvio.tank

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val scope = MainScope()
    private var server: PhoneConfigServer? = null
    private var currentType = "movie"
    private lateinit var recycler: RecyclerView
    private lateinit var statusText: TextView
    private lateinit var playerToggleBtn: Button
    private val adapter = PosterAdapter { item ->
        startActivity(
            Intent(this, DetailActivity::class.java)
                .putExtra("type", item.type)
                .putExtra("id", item.id)
                .putExtra("name", item.name)
                .putExtra("poster", item.poster)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0E0E14"))
            val pad = UiHelpers.dp(context, 20)
            setPadding(pad, UiHelpers.dp(context, 14), pad, UiHelpers.dp(context, 10))
        }

        // Top Navigation Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiHelpers.dp(context, 12) }
        }

        val moviesBtn = makeNavButton("Movies") {
            currentType = "movie"
            loadCatalog()
        }
        val seriesBtn = makeNavButton("Series") {
            currentType = "series"
            loadCatalog()
        }
        val searchBtn = makeNavButton("Search") { showSearchDialog() }
        playerToggleBtn = makeNavButton(playerLabel()) {
            val next = !AddonStore.useExternalPlayer(this)
            AddonStore.setExternalPlayer(this, next)
            playerToggleBtn.text = playerLabel()
            Toast.makeText(this, "Playback: ${playerLabel()}", Toast.LENGTH_SHORT).show()
        }

        val ipLabel = TextView(this).apply {
            text = "Addons: http://${UiHelpers.getLocalIpAddress()}:8765"
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 13f
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        topBar.addView(moviesBtn)
        topBar.addView(seriesBtn)
        topBar.addView(searchBtn)
        topBar.addView(playerToggleBtn)
        topBar.addView(ipLabel)

        statusText = TextView(this).apply {
            text = "Loading catalog..."
            setTextColor(Color.parseColor("#AAAAAA"))
            textSize = 13f
            setPadding(0, 0, 0, UiHelpers.dp(context, 8))
        }

        recycler = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 5)
            adapter = this@MainActivity.adapter
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        root.addView(topBar)
        root.addView(statusText)
        root.addView(recycler)
        setContentView(root)

        startConfigServer()
        loadCatalog()
        moviesBtn.requestFocus()
    }

    private fun startConfigServer() {
        runCatching {
            server = PhoneConfigServer(this, 8765) {
                runOnUiThread {
                    playerToggleBtn.text = playerLabel()
                    Toast.makeText(this, "Config updated from phone", Toast.LENGTH_SHORT).show()
                }
            }.also { it.start() }
        }
    }

    private fun playerLabel(): String =
        if (AddonStore.useExternalPlayer(this)) "Player: External" else "Player: Exo"

    private fun makeNavButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 13f
            background = UiHelpers.focusableBg(context)
            isFocusable = true
            val h = UiHelpers.dp(context, 12)
            val v = UiHelpers.dp(context, 6)
            setPadding(h, v, h, v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiHelpers.dp(context, 10) }
            setOnClickListener { onClick() }
        }
    }

    private fun showSearchDialog() {
        val input = EditText(this).apply {
            hint = "Title to search..."
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Search ${if (currentType == "movie") "Movies" else "Series"}")
            .setView(input)
            .setPositiveButton("Search") { _, _ ->
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) loadCatalog(q)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadCatalog(query: String? = null) {
        statusText.text = if (query == null) "Loading popular $currentType..." else "Searching \"$query\"..."
        scope.launch {
            val items = AddonEngine.fetchCatalog(currentType, query)
            adapter.submit(items)
            statusText.text = if (items.isEmpty()) {
                "No results found (check internet or try another query)."
            } else {
                "${items.size} titles • Open http://${UiHelpers.getLocalIpAddress()}:8765 on your phone to add stream addons"
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        server?.stop()
        scope.cancel()
    }

    private class PosterAdapter(
        private val onClick: (MetaItem) -> Unit
    ) : RecyclerView.Adapter<PosterAdapter.VH>() {

        private var items: List<MetaItem> = emptyList()

        fun submit(newItems: List<MetaItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        class VH(val container: LinearLayout, val img: ImageView, val title: TextView) :
            RecyclerView.ViewHolder(container)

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
                    val m = UiHelpers.dp(ctx, 6)
                    setMargins(m, m, m, m)
                }
            }
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#181822"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    UiHelpers.dp(ctx, 185)
                )
            }
            val title = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, UiHelpers.dp(ctx, 6), 0, 0)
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
                size(240, 360) // Keeps memory footprint low on 1 GB RAM
                crossfade(false)
            }
            holder.container.setOnClickListener { onClick(item) }
        }
    }
}