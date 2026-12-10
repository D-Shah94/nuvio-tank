package com.nuvio.tank

import android.content.Context
import android.util.AttributeSet
import android.view.FocusFinder
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout

/**
 * TV-safe horizontal root layout coordinating the left navigation rail (`railContainer`)
 * and right content pane (`contentContainer`).
 *
 * Keeps `railContainer` set to `FOCUS_BLOCK_DESCENDANTS` while the user is browsing
 * `contentContainer`, making it impossible for fast-hold DPAD_DOWN, Settings ScrollView
 * edges, or RecyclerView ViewHolder recycling to accidentally leak focus into the sidebar.
 *
 * The sidebar is unlocked ONLY on explicit DPAD_LEFT from the left edge of `contentContainer`
 * or when `focusSidebar()` is called (e.g. via KEYCODE_BACK).
 */
class TvRootLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    var railContainer: ViewGroup? = null
    var contentContainer: ViewGroup? = null

    /** Returns the active sidebar button to focus when intentionally entering the rail. */
    var resolveSidebarTarget: (() -> View?)? = null

    /** Returns the preferred top-level focus target when entering `contentContainer` via DPAD_RIGHT. */
    var resolveContentEntryTarget: (() -> View?)? = null

    fun lockSidebar() {
        val rail = railContainer ?: return
        if (rail.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
            rail.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
    }

    fun unlockSidebar() {
        val rail = railContainer ?: return
        if (rail.descendantFocusability != ViewGroup.FOCUS_AFTER_DESCENDANTS) {
            rail.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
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
        if (content.requestFocus()) return true
        // No focusable child exists yet in content -> keep sidebar accessible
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

    override fun requestChildFocus(child: View?, focused: View?) {
        super.requestChildFocus(child, focused)
        if (isInContent(focused)) {
            lockSidebar()
        } else if (isInRail(focused)) {
            unlockSidebar()
        }
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        if (focused == null) return super.focusSearch(null, direction)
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
                        // True left edge of content -> unlock sidebar and return active rail item
                        unlockAndGetSidebarTarget() ?: focused
                    }
                }
                else -> super.focusSearch(focused, direction)
            }
        }

        return super.focusSearch(focused, direction)
    }
}
