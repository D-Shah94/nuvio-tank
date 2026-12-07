package com.nuvio.tank

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import java.net.Inet4Address
import java.net.NetworkInterface

object UiHelpers {
    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun focusableBg(
        context: Context,
        normalColor: Int = Color.parseColor("#1C1C26"),
        focusedColor: Int = Color.parseColor("#28283A"),
        strokeColor: Int = Color.parseColor("#00E5FF"),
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
            setStroke(dp(context, 1), Color.parseColor("#2E2E3E"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_selected), focused)
            addState(intArrayOf(), normal)
        }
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
}
