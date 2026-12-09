package com.nuvio.tank

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

object ThemeColors {
    val BG_ROOT = Color.parseColor("#0A0B11")
    val BG_RAIL = Color.parseColor("#10121C")
    val BG_SURFACE = Color.parseColor("#171A27")
    val BG_SURFACE_FOCUS = Color.parseColor("#242B42")
    @Volatile
    var ACCENT: Int = Color.parseColor("#00E5FF")
        private set

    @Volatile
    var ACCENT_DIM: Int = Color.parseColor("#123A44")
        private set

    val ACCENT_PRESETS: List<Triple<String, String, Pair<String, String>>> = listOf(
        Triple("cyan", "Cyan (Default)", "#00E5FF" to "#123A44"),
        Triple("pink", "Nuvio Pink", "#EC4899" to "#4A1530"),
        Triple("white", "Pure White", "#F4F6FA" to "#2A3042"),
        Triple("red", "Cinema Red", "#EF4444" to "#4C1717"),
        Triple("blue", "Electric Blue", "#3B82F6" to "#152C52"),
        Triple("purple", "Violet", "#A855F7" to "#361A54"),
        Triple("green", "Emerald", "#22C55E" to "#123B24"),
        Triple("orange", "Amber Orange", "#F97316" to "#4D260C")
    )

    fun applyAccent(key: String) {
        val preset = ACCENT_PRESETS.firstOrNull { it.first.equals(key, ignoreCase = true) }
            ?: ACCENT_PRESETS.first()
        ACCENT = Color.parseColor(preset.third.first)
        ACCENT_DIM = Color.parseColor(preset.third.second)
    }

    fun accentLabel(key: String): String =
        ACCENT_PRESETS.firstOrNull { it.first.equals(key, ignoreCase = true) }?.second ?: "Cyan (Default)"
    val TEXT_PRIMARY = Color.parseColor("#F4F6FA")
    val TEXT_SECONDARY = Color.parseColor("#9DA5B8")
    val TEXT_MUTED = Color.parseColor("#6B748B")
    val BORDER_NORMAL = Color.parseColor("#262B3E")
    val BADGE_GOOD = Color.parseColor("#164E35")
    val BADGE_GOOD_TEXT = Color.parseColor("#6EE7B7")
    val BADGE_WARN = Color.parseColor("#543812")
    val BADGE_WARN_TEXT = Color.parseColor("#FCD34D")
    val BADGE_INFO = Color.parseColor("#1B365D")
    val BADGE_INFO_TEXT = Color.parseColor("#93C5FD")
    val DANGER = Color.parseColor("#7F1D1D")
}

object UiHelpers {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeToast: Toast? = null

    fun showQuickToast(context: Context, message: String, long: Boolean = false) {
        val appCtx = context.applicationContext
        val showBlock = {
            activeToast?.cancel()
            activeToast = Toast.makeText(
                appCtx,
                message,
                if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).also { it.show() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            showBlock()
        } else {
            mainHandler.post(showBlock)
        }
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun roundedBg(
        context: Context,
        fillColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeDp: Int = 0,
        radiusDp: Int = 8
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dp(context, radiusDp).toFloat()
        if (strokeDp > 0) setStroke(dp(context, strokeDp), strokeColor)
    }

    fun focusableBg(
        context: Context,
        normalColor: Int = ThemeColors.BG_SURFACE,
        focusedColor: Int = ThemeColors.BG_SURFACE_FOCUS,
        strokeColor: Int = ThemeColors.ACCENT,
        radiusDp: Int = 8
    ): StateListDrawable {
        val r = dp(context, radiusDp).toFloat()
        val focused = GradientDrawable().apply {
            setColor(focusedColor)
            cornerRadius = r
            setStroke(dp(context, 3), strokeColor)
        }
        val normal = GradientDrawable().apply {
            setColor(normalColor)
            cornerRadius = r
            setStroke(dp(context, 1), ThemeColors.BORDER_NORMAL)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_selected), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun navItemBg(context: Context, active: Boolean): StateListDrawable {
        val r = dp(context, 8).toFloat()
        val focused = GradientDrawable().apply {
            setColor(ThemeColors.ACCENT_DIM)
            cornerRadius = r
            setStroke(dp(context, 2), ThemeColors.ACCENT)
        }
        val normal = GradientDrawable().apply {
            setColor(if (active) Color.parseColor("#1A2336") else Color.TRANSPARENT)
            cornerRadius = r
            if (active) setStroke(dp(context, 1), Color.parseColor("#2A4B5C"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun makeBadge(context: Context, text: String, bgColor: Int, textColor: Int): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(textColor)
            textSize = 10.5f
            background = roundedBg(context, bgColor, radiusDp = 4)
            val h = dp(context, 6)
            val v = dp(context, 2)
            setPadding(h, v, h, v)
        }
    }

    /**
     * Dark D-pad-first modal picker that never crashes on Fire OS 5 themes and
     * restores focus directly to [restoreFocusTo] upon dismissal.
     */
    fun showTvPickerDialog(
        context: Context,
        title: String,
        options: List<String>,
        selectedIndex: Int = -1,
        restoreFocusTo: View? = null,
        onSelected: (Int) -> Unit
    ) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(
                context,
                ThemeColors.BG_RAIL,
                ThemeColors.ACCENT,
                strokeDp = 1,
                radiusDp = 12
            )
            val p = dp(context, 18)
            setPadding(p, p, p, p)
        }

        panel.addView(TextView(context).apply {
            text = title
            setTextColor(ThemeColors.ACCENT)
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(context, 12))
        })

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                dp(context, 390),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val listBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var focusTarget: Button? = null

        options.forEachIndexed { idx, label ->
            val isSel = idx == selectedIndex
            val btn = Button(context).apply {
                text = if (isSel) "✓  $label" else label
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(if (isSel) ThemeColors.ACCENT else ThemeColors.TEXT_PRIMARY)
                textSize = 13f
                isFocusable = true
                background = focusableBg(
                    context,
                    normalColor = if (isSel) ThemeColors.ACCENT_DIM else ThemeColors.BG_SURFACE
                )
                val h = dp(context, 12)
                val v = dp(context, 9)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(context, 6) }
                setOnFocusChangeListener { _, hasFocus ->
                    typeface = if (hasFocus || isSel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(
                        when {
                            hasFocus -> Color.WHITE
                            isSel -> ThemeColors.ACCENT
                            else -> ThemeColors.TEXT_PRIMARY
                        }
                    )
                }
                setOnClickListener {
                    dialog.dismiss()
                    onSelected(idx)
                }
            }
            if (isSel || focusTarget == null) focusTarget = btn
            listBox.addView(btn)
        }

        scroll.addView(listBox)
        panel.addView(scroll)

        dialog.setContentView(panel)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val maxH = (context.resources.displayMetrics.heightPixels * 0.80).toInt()
            setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (options.size > 7) {
                scroll.layoutParams = LinearLayout.LayoutParams(dp(context, 390), maxH - dp(context, 90))
            }
        }
        dialog.setOnDismissListener {
            restoreFocusTo?.post { restoreFocusTo.requestFocus() }
        }
        dialog.show()
        focusTarget?.post {
            val target = focusTarget ?: return@post
            target.requestFocus()
            scroll.post {
                val targetY = (target.top - dp(context, 90)).coerceAtLeast(0)
                scroll.scrollTo(0, targetY)
            }
        }
    }

    fun languageDisplayName(code: String?): String {
        val raw = code?.trim()?.lowercase()?.substringBefore("-")?.substringBefore("_")
        if (raw.isNullOrBlank() || raw == "und") return "Undetermined"
        return when (raw) {
            "en", "eng" -> "English"
            "ja", "jpn" -> "Japanese"
            "pl", "pol" -> "Polish"
            "ru", "rus" -> "Russian"
            "es", "spa" -> "Spanish"
            "fr", "fra", "fre" -> "French"
            "de", "deu", "ger" -> "German"
            "it", "ita" -> "Italian"
            "pt", "por" -> "Portuguese"
            "hi", "hin" -> "Hindi"
            "ar", "ara" -> "Arabic"
            "ko", "kor" -> "Korean"
            "zh", "zho", "chi" -> "Chinese"
            "tr", "tur" -> "Turkish"
            "nl", "nld", "dut" -> "Dutch"
            "uk", "ukr" -> "Ukrainian"
            "sv", "swe" -> "Swedish"
            "qad", "nar" -> "Audio Description"
            else -> runCatching {
                Locale(raw).getDisplayLanguage(Locale.ENGLISH).replaceFirstChar { it.uppercase() }
            }.getOrDefault(raw.uppercase())
        }
    }

    fun formatDurationMs(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val hrs = totalSec / 3600
        val mins = (totalSec % 3600) / 60
        val secs = totalSec % 60
        return if (hrs > 0) String.format("%d:%02d:%02d", hrs, mins, secs)
        else String.format("%02d:%02d", mins, secs)
    }

    fun formatDurationSec(sec: Long): String {
        if (sec <= 0L) return "LIVE"
        return formatDurationMs(sec * 1000L)
    }

    fun getLocalIpAddress(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }

            val ordered = interfaces.sortedBy { iface ->
                when {
                    iface.name.startsWith("wlan") -> 0
                    iface.name.startsWith("eth") -> 1
                    iface.name.startsWith("p2p") -> 3
                    else -> 2
                }
            }

            ordered.flatMap { it.inetAddresses.toList() }
                .firstOrNull {
                    !it.isLoopbackAddress &&
                        it is Inet4Address &&
                        it.hostAddress != "192.168.49.1"
                }
                ?.hostAddress ?: "check-wifi"
        }.getOrDefault("check-wifi")
    }

    fun generateQrBitmap(content: String, sizePx: Int = 360): Bitmap? {
        return runCatching {
            val hints = mapOf(EncodeHintType.MARGIN to 2)
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                val offset = y * sizePx
                for (x in 0 until sizePx) {
                    pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            bmp.setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
            bmp
        }.getOrNull()
    }
}
