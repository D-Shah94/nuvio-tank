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
 * TV-safe RecyclerView that:
 * - Prevents fast-hold D-pad scrolling from leaking focus into the left sidebar or top header
 * - Uses adapter-position edge detection without false positives when ViewHolders recycle
 * - Stops fast-hold DPAD_UP cleanly at Row 0; a fresh tap of DPAD_UP routes to `topFocusTarget`
 * - Routes DPAD_LEFT from the true left edge cleanly to `onLeftEdgeTarget` (sidebar unlock)
 */
class TvSafeRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    /** Optional predicate returning true when a focus candidate belongs to the left sidebar. */
    var isSidebarView: ((View) -> Boolean)? = null

    /** Allow D-pad UP at Row 0 to move focus up to a header/filter bar above the list. */
    var allowFocusOutTop: Boolean = true

    /** Explicit view to focus when pressing DPAD_UP from Row 0 (solves right-aligned header buttons). */
    var topFocusTarget: (() -> View?)? = null

    /** Optional provider returning the sidebar view when intentionally pressing DPAD_LEFT at the left edge. */
    var onLeftEdgeTarget: (() -> View?)? = null

    /** Allow D-pad DOWN at the very bottom row to leave a vertical list (default false to prevent escape). */
    var allowFocusOutBottom: Boolean = false

    /** Block D-pad RIGHT from escaping past the right edge of the list/grid. */
    var trapRightEdge: Boolean = true

    /** Minimum ms between repeated D-pad events while holding a direction button (single taps stay 0ms). */
    var keyRepeatThrottleMs: Long = 110L

    private var lastRepeatHandledAt = 0L
    private var isRepeatingKey = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isDpad = event.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT

        if (isDpad && event.action == KeyEvent.ACTION_UP) {
            isRepeatingKey = false
        }
        if (isDpad && event.action == KeyEvent.ACTION_DOWN) {
            isRepeatingKey = event.repeatCount > 0
            if (event.repeatCount > 0) {
                val now = SystemClock.uptimeMillis()
                if (now - lastRepeatHandledAt < keyRepeatThrottleMs) {
                    return true
                }
                lastRepeatHandledAt = now
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        if (focused == null) return super.focusSearch(null, direction)
        val lm = layoutManager
        val isHorizontalRow = lm is LinearLayoutManager &&
            lm !is GridLayoutManager &&
            lm.orientation == HORIZONTAL

        // Explicit top-edge escape for vertical lists/grids (only on fresh UP press, never mid-hold)
        if (direction == View.FOCUS_UP && !isHorizontalRow && isAtTopEdge(focused)) {
            if (!allowFocusOutTop || isRepeatingKey) return focused
            val explicitTop = topFocusTarget?.invoke()?.takeIf { it.isShown && it.isFocusable }
            if (explicitTop != null) return explicitTop
        }

        // Explicit left-edge escape to sidebar when at column 0 / horizontal item 0
        if (direction == View.FOCUS_LEFT && isAtLeftEdge(focused)) {
            val leftTarget = onLeftEdgeTarget?.invoke()?.takeIf { it.isShown && it.isFocusable }
            if (leftTarget != null) return leftTarget
        }

        val candidate = super.focusSearch(focused, direction)
        val candidateInside = isDescendant(candidate)

        when (direction) {
            View.FOCUS_DOWN -> {
                if (candidate != null && isSidebarView?.invoke(candidate) == true) return focused
                if (!isHorizontalRow) {
                    if (candidate == null) return focused
                    if (!candidateInside && (!allowFocusOutBottom || !isAtBottomEdge(focused))) return focused
                }
            }
            View.FOCUS_UP -> {
                if (candidate != null && isSidebarView?.invoke(candidate) == true) return focused
                if (!isHorizontalRow) {
                    if (!isAtTopEdge(focused)) {
                        if (!candidateInside) return focused
                    } else if (!candidateInside && (!allowFocusOutTop || isRepeatingKey)) {
                        return focused
                    }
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

    private fun isAtTopEdge(focused: View): Boolean {
        val child = findContainingItemView(focused) ?: return false
        val pos = getChildAdapterPosition(child)
        if (pos == NO_POSITION) return false
        return when (val lm = layoutManager) {
            is GridLayoutManager -> pos < lm.spanCount
            is LinearLayoutManager -> if (lm.orientation == VERTICAL) pos == 0 else true
            else -> pos == 0
        }
    }

    private fun isAtBottomEdge(focused: View): Boolean {
        val total = adapter?.itemCount ?: 0
        if (total <= 0) return true
        val child = findContainingItemView(focused) ?: return false
        val pos = getChildAdapterPosition(child)
        if (pos == NO_POSITION) return false
        return when (val lm = layoutManager) {
            is GridLayoutManager -> {
                val lastRowStart = ((total - 1) / lm.spanCount) * lm.spanCount
                pos >= lastRowStart
            }
            is LinearLayoutManager -> if (lm.orientation == VERTICAL) pos >= total - 1 else true
            else -> pos >= total - 1
        }
    }

    private fun isAtLeftEdge(focused: View): Boolean {
        val child = findContainingItemView(focused) ?: return false
        val pos = getChildAdapterPosition(child)
        if (pos == NO_POSITION) return false
        return when (val lm = layoutManager) {
            is GridLayoutManager -> (pos % lm.spanCount) == 0
            is LinearLayoutManager -> if (lm.orientation == HORIZONTAL) pos == 0 else true
            else -> true
        }
    }
}
