package com.nuvio.tank

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface

object ThemeColors {
    val BG_ROOT = Color.parseColor("#0B0C12")
    val BG_RAIL = Color.parseColor("#11131C")
    val BG_SURFACE = Color.parseColor("#171A26")
    val BG_SURFACE_FOCUS = Color.parseColor("#23283B")
    val ACCENT = Color.parseColor("#00E5FF")
    val ACCENT_DIM = Color.parseColor("#123A44")
    val TEXT_PRIMARY = Color.parseColor("#F4F6FA")
    val TEXT_SECONDARY = Color.parseColor("#9DA5B8")
    val BORDER_NORMAL = Color.parseColor("#25293A")
    val BADGE_GOOD = Color.parseColor("#164E35")
    val BADGE_GOOD_TEXT = Color.parseColor("#6EE7B7")
    val BADGE_WARN = Color.parseColor("#543812")
    val BADGE_WARN_TEXT = Color.parseColor("#FCD34D")
    val BADGE_INFO = Color.parseColor("#1B365D")
    val BADGE_INFO_TEXT = Color.parseColor("#93C5FD")
    val DANGER = Color.parseColor("#7F1D1D")
}

object UiHelpers {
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
            setColor(if (active) Color.parseColor("#1A2233") else Color.TRANSPARENT)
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

    fun formatDurationMs(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val hrs = totalSec / 3600
        val mins = (totalSec % 3600) / 60
        val secs = totalSec % 60
        return if (hrs > 0) String.format("%d:%02d:%02d", hrs, mins, secs)
        else String.format("%02d:%02d", mins, secs)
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
