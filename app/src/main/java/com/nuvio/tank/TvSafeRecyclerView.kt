package com.nuvio.tank

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * TV-safe RecyclerView that stops fast D-pad scrolling from leaking focus
 * into the left navigation rail while keeping intentional cross-row and left-edge navigation intact.
 */
class TvSafeRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    /** Optional predicate returning true when a focus candidate belongs to the left sidebar. */
    var isSidebarView: ((View) -> Boolean)? = null

    /** Allow D-pad UP at the very top row to move focus to a filter bar above the list. */
    var allowFocusOutTop: Boolean = true

    /** Allow D-pad DOWN at the very bottom row to leave a vertical list (default false to prevent wrap/escape). */
    var allowFocusOutBottom: Boolean = false

    /** Block D-pad RIGHT from escaping past the right edge of the list/grid. */
    var trapRightEdge: Boolean = true

    /** Minimum ms between repeated D-pad events while holding a direction button (single taps stay 0ms). */
    var keyRepeatThrottleMs: Long = 65L

    private var lastRepeatHandledAt = 0L

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastRepeatHandledAt < keyRepeatThrottleMs) {
                        return true
                    }
                    lastRepeatHandledAt = now
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        if (focused == null) return super.focusSearch(null, direction)
        val candidate = super.focusSearch(focused, direction)
        val candidateInside = isDescendant(candidate)
        val lm = layoutManager
        val isHorizontalRow = lm is LinearLayoutManager &&
            lm !is GridLayoutManager &&
            lm.orientation == HORIZONTAL

        when (direction) {
            View.FOCUS_DOWN -> {
                if (candidate != null && isSidebarView?.invoke(candidate) == true) return focused
                if (!isHorizontalRow) {
                    if (candidate == null) return focused
                    if (!candidateInside && (canScrollVertically(1) || !allowFocusOutBottom)) return focused
                }
            }
            View.FOCUS_UP -> {
                if (candidate != null && isSidebarView?.invoke(candidate) == true) return focused
                if (!isHorizontalRow) {
                    if (!candidateInside && canScrollVertically(-1)) return focused
                    if (!candidateInside && !allowFocusOutTop) return focused
                }
            }
            View.FOCUS_RIGHT -> {
                if (trapRightEdge && !candidateInside) return focused
            }
            View.FOCUS_LEFT -> {
                if (!candidateInside && !isAtLeftEdge(focused)) return focused
            }
        }
        return candidate
    }

    private fun isDescendant(view: View?): Boolean {
        var current = view
        while (current != null) {
            if (current === this) return true
            current = current.parent as? View
        }
        return false
    }

    private fun isAtLeftEdge(focused: View): Boolean {
        val child = findContainingItemView(focused) ?: return true
        val pos = getChildAdapterPosition(child)
        if (pos == NO_POSITION) return true
        return when (val lm = layoutManager) {
            is GridLayoutManager -> (pos % lm.spanCount) == 0
            is LinearLayoutManager -> if (lm.orientation == HORIZONTAL) pos == 0 else true
            else -> true
        }
    }
}
