package com.nuvio.tank

import android.content.Context
import android.util.AttributeSet
import android.view.FocusFinder
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import java.lang.ref.WeakReference

/**
 * TV-safe horizontal root layout coordinating the left navigation rail (`railContainer`)
 * and right content pane (`contentContainer`).
 *
 * - Keeps `railContainer` strictly non-focusable while browsing `contentContainer`
 * - Tracks the active `RecyclerView` & adapter position so transient null-focus recovery
 *   restores focus right inside the list instead of jumping up to the top header bar
 */
class TvRootLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    var railContainer: ViewGroup? = null
        set(value) {
            field = value
            value?.isFocusable = false
            value?.isFocusableInTouchMode = false
        }

    var contentContainer: ViewGroup? = null

    /** Returns the active sidebar button to focus when intentionally entering the rail. */
    var resolveSidebarTarget: (() -> View?)? = null

    /** Returns the preferred top-level focus target when entering `contentContainer` via DPAD_RIGHT. */
    var resolveContentEntryTarget: (() -> View?)? = null

    /** Called whenever focus state switches between expanded sidebar (`true`) and content (`false`). */
    var onSidebarFocusStateChanged: ((expanded: Boolean) -> Unit)? = null

    private var sidebarLocked: Boolean = false
    private var lastReportedExpanded: Boolean? = null
    private var lastFocusedRecyclerRef: WeakReference<RecyclerView>? = null
    private var lastFocusedAdapterPos: Int = RecyclerView.NO_POSITION

    private fun notifyExpandedState(expanded: Boolean) {
        if (lastReportedExpanded != expanded) {
            lastReportedExpanded = expanded
            onSidebarFocusStateChanged?.invoke(expanded)
        }
    }

    fun lockSidebar() {
        sidebarLocked = true
        val rail = railContainer ?: return
        rail.isFocusable = false
        rail.isFocusableInTouchMode = false
        if (rail.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
            rail.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        notifyExpandedState(false)
    }

    fun unlockSidebar() {
        sidebarLocked = false
        val rail = railContainer ?: return
        rail.isFocusable = false
        rail.isFocusableInTouchMode = false
        if (rail.descendantFocusability != ViewGroup.FOCUS_AFTER_DESCENDANTS) {
            rail.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        notifyExpandedState(true)
    }

    fun unlockAndGetSidebarTarget(explicitTarget: View? = null): View? {
        unlockSidebar()
        val target = explicitTarget ?: resolveSidebarTarget?.invoke()
        return target?.takeIf { it.isShown && it.isFocusable }
    }

    fun focusSidebar(explicitTarget: View? = null): Boolean {
        val target = unlockAndGetSidebarTarget(explicitTarget) ?: return false
        return target.requestFocus()
    }

    fun focusContent(explicitTarget: View? = null): Boolean {
        val content = contentContainer ?: return false
        lockSidebar()
        val direct = explicitTarget?.takeIf { it.isShown && it.isFocusable }
        if (direct != null && direct.requestFocus()) return true
        val entry = resolveContentEntryTarget?.invoke()?.takeIf { it.isShown && it.isFocusable }
        if (entry != null && entry.requestFocus()) return true
        val fallback = FocusFinder.getInstance().findNextFocus(content, null, View.FOCUS_DOWN)
        if (fallback != null && fallback.requestFocus()) return true
        if (content.requestFocus()) return true
        unlockSidebar()
        return false
    }

    fun isInRail(view: View?): Boolean {
        val rail = railContainer ?: return false
        var cur = view
        while (cur != null) {
            if (cur === rail) return true
            cur = cur.parent as? View
        }
        return false
    }

    fun isInContent(view: View?): Boolean {
        val content = contentContainer ?: return false
        var cur = view
        while (cur != null) {
            if (cur === content) return true
            cur = cur.parent as? View
        }
        return false
    }

    private fun rememberRecyclerFocus(focused: View) {
        var cur: View? = focused
        val content = contentContainer
        while (cur != null && cur !== content) {
            if (cur is RecyclerView) {
                lastFocusedRecyclerRef = WeakReference(cur)
                val itemView = cur.findContainingItemView(focused)
                val pos = if (itemView != null) cur.getChildAdapterPosition(itemView) else RecyclerView.NO_POSITION
                if (pos != RecyclerView.NO_POSITION) {
                    lastFocusedAdapterPos = pos
                }
                return
            }
            cur = cur.parent as? View
        }
    }

    private fun recoverLastRecyclerFocus(): Boolean {
        val rv = lastFocusedRecyclerRef?.get() ?: return false
        if (!rv.isAttachedToWindow || !rv.isShown || !isInContent(rv)) return false
        val count = rv.adapter?.itemCount ?: 0
        if (count <= 0) return false

        if (lastFocusedAdapterPos != RecyclerView.NO_POSITION) {
            val clamped = lastFocusedAdapterPos.coerceIn(0, count - 1)
            val vh = rv.findViewHolderForAdapterPosition(clamped)
            if (vh != null && vh.itemView.isShown && vh.itemView.requestFocus()) {
                return true
            }
        }
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            if (child != null && child.isShown && child.requestFocus()) {
                return true
            }
        }
        return false
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (sidebarLocked && event.action == KeyEvent.ACTION_DOWN && findFocus() == null) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (recoverLastRecyclerFocus()) return true
                    if (focusContent()) return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (focusSidebar()) return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun requestChildFocus(child: View?, focused: View?) {
        super.requestChildFocus(child, focused)
        if (focused != null && isInContent(focused)) {
            lockSidebar()
            rememberRecyclerFocus(focused)
        } else if (focused != null && focused !== railContainer && isInRail(focused) && !sidebarLocked) {
            notifyExpandedState(true)
        }
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        if (focused == null) {
            return if (sidebarLocked) {
                val rv = lastFocusedRecyclerRef?.get()
                if (rv != null && rv.isAttachedToWindow && rv.isShown && isInContent(rv) && rv.childCount > 0) {
                    rv.getChildAt(0)
                } else {
                    resolveContentEntryTarget?.invoke()?.takeIf { it.isShown && it.isFocusable }
                        ?: contentContainer?.let { FocusFinder.getInstance().findNextFocus(it, null, View.FOCUS_DOWN) }
                }
            } else {
                super.focusSearch(null, direction)
            }
        }
        val rail = railContainer
        val content = contentContainer

        // 1. Navigating inside the left sidebar rail
        if (rail != null && isInRail(focused)) {
            return when (direction) {
                View.FOCUS_UP, View.FOCUS_DOWN -> {
                    FocusFinder.getInstance().findNextFocus(rail, focused, direction) ?: focused
                }
                View.FOCUS_LEFT -> focused
                View.FOCUS_RIGHT -> {
                    val preferred = resolveContentEntryTarget?.invoke()
                        ?.takeIf { it.isShown && it.isFocusable }
                    if (preferred != null) {
                        preferred
                    } else if (content != null) {
                        FocusFinder.getInstance().findNextFocus(content, focused, View.FOCUS_RIGHT)
                            ?: FocusFinder.getInstance().findNextFocus(content, null, View.FOCUS_DOWN)
                            ?: focused
                    } else {
                        focused
                    }
                }
                else -> super.focusSearch(focused, direction)
            }
        }

        // 2. Navigating inside the right content pane
        if (content != null && isInContent(focused)) {
            return when (direction) {
                View.FOCUS_UP, View.FOCUS_DOWN, View.FOCUS_RIGHT -> {
                    lockSidebar()
                    val next = FocusFinder.getInstance().findNextFocus(content, focused, direction)
                    if (next != null && !isInRail(next)) next else focused
                }
                View.FOCUS_LEFT -> {
                    val insideLeft = FocusFinder.getInstance().findNextFocus(content, focused, View.FOCUS_LEFT)
                    if (insideLeft != null && insideLeft !== focused && !isInRail(insideLeft)) {
                        insideLeft
                    } else {
                        unlockAndGetSidebarTarget() ?: focused
                    }
                }
                else -> super.focusSearch(focused, direction)
            }
        }

        return super.focusSearch(focused, direction)
    }
}
