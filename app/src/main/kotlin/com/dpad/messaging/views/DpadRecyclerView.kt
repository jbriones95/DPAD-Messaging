package com.dpad.messaging.views

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * A RecyclerView subclass with proper D-Pad boundary navigation for dumbphone use.
 *
 * Standard RecyclerView absorbs all D-Pad key events even at list boundaries,
 * leaving focus stuck with no way to reach sibling views (toolbar, compose bar).
 *
 * This implementation:
 *  - Passes FOCUS_UP out of the list when the first item is already visible/focused
 *  - Passes FOCUS_DOWN out of the list when the last item is already visible/focused
 *  - Preserves normal intra-list navigation for all other cases
 */
class DpadRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    /** Called when the user tries to navigate UP past the first item. */
    var onTopEdgeReached: (() -> Unit)? = null

    /** Called when the user tries to navigate DOWN past the last item. */
    var onBottomEdgeReached: (() -> Unit)? = null

    /** Optional horizontal exits for lists whose toolbar is above the list. */
    var onLeftNavigation: (() -> Unit)? = null
    var onRightNavigation: (() -> Unit)? = null

    /** Keeps UP on the first item instead of falling through to a view above the list. */
    var consumeUpAtTop: Boolean = false

    override fun focusSearch(focused: View, direction: Int): View? {
        val lm = layoutManager as? LinearLayoutManager

        if (lm != null) {
            if (direction == FOCUS_UP || direction == FOCUS_DOWN) {
                // A momentarily detached child has no adapter position. Do not
                // fall through to FocusFinder with a stale view; just keep focus.
                if (getFocusedAdapterPosition(focused) == RecyclerView.NO_POSITION) return null
            }
            when (direction) {
                FOCUS_UP -> {
                    val firstVisible = lm.findFirstVisibleItemPosition()
                    val focusedPos = getFocusedAdapterPosition(focused)
                    // At the top of the list there may be non-focusable rows
                    // above the focused item (e.g. a date header at position 0),
                    // so checking only focusedPos <= 0 misses the edge and lets
                    // focus escape above the list.
                    // Do not treat an unresolved focused view as the top edge:
                    // during a fast scroll the old child can be momentarily
                    // detached. Escaping then would jump to the toolbar even
                    // though earlier messages still exist above.
                    val atTop = focusedPos != RecyclerView.NO_POSITION &&
                        firstVisible == 0 &&
                        !hasFocusableItemBefore(focusedPos)
                    if (atTop) {
                        val handler = onTopEdgeReached
                        if (handler != null) {
                            handler.invoke()
                            return null
                        }
                        if (consumeUpAtTop) return focused
                        // Let the framework find the next focusable view above this RecyclerView
                        return focusSearchParent(direction)
                    }
                }
                FOCUS_LEFT, FOCUS_RIGHT -> {
                    // Focus inside a nested horizontal RecyclerView (e.g. the
                    // attachment strip) must move within that list first;
                    // only exit sideways at its edge.
                    if (!isInNestedRecyclerView(focused)) {
                        val callback = if (direction == FOCUS_LEFT) onLeftNavigation else onRightNavigation
                        callback?.invoke()
                        if (callback != null) return null
                    }
                }
                FOCUS_DOWN -> {
                    val itemCount = adapter?.itemCount ?: 0
                    val lastVisible = lm.findLastVisibleItemPosition()
                    val focusedPos = getFocusedAdapterPosition(focused)
                    val atBottom = itemCount > 0 && lastVisible >= itemCount - 1 &&
                        focusedPos != RecyclerView.NO_POSITION &&
                        !hasFocusableItemAfter(focusedPos)
                    if (atBottom) {
                        val handled = onBottomEdgeReached
                        if (handled != null) {
                            // The callback fully owns focus handling; skip the default
                            // focus search so it can't override where the callback
                            // requested (e.g. returning to the compose field).
                            handled.invoke()
                            return null
                        }
                        return focusSearchParent(direction)
                    }
                }
            }
        }

        return super.focusSearch(focused, direction)
    }

    /** True when any laid-out item before [position] contains a focusable view. */
    private fun hasFocusableItemBefore(position: Int): Boolean {
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val childPos = getChildAdapterPosition(child)
            if (childPos in 0 until position &&
                findFocusableDescendant(child) != null
            ) {
                return true
            }
        }
        return false
    }

    /** True when any laid-out item after [position] contains a focusable view. */
    private fun hasFocusableItemAfter(position: Int): Boolean {
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val childPos = getChildAdapterPosition(child)
            if (childPos > position && findFocusableDescendant(child) != null) {
                return true
            }
        }
        return false
    }

    /** True when [view] sits inside a different RecyclerView nested in an item. */
    private fun isInNestedRecyclerView(view: View): Boolean {
        var current: android.view.ViewParent? = view.parent
        while (current != null && current !== this) {
            if (current is RecyclerView) return true
            current = current.parent
        }
        return false
    }

    /**
     * Returns adapter position for any view inside an item (not only direct children).
     * Prevents ClassCastException when focus lands on nested views with non-RV LayoutParams.
     */
    private fun getFocusedAdapterPosition(focused: View): Int {
        val itemView = findContainingItemView(focused) ?: return RecyclerView.NO_POSITION
        return getChildAdapterPosition(itemView)
    }

    /** Requests focus search starting from this RecyclerView's perspective (not from a child). */
    private fun focusSearchParent(direction: Int): View? {
        return parent?.let {
            if (it is View) it.focusSearch(direction) else null
        }
    }

    /**
     * Requests focus on the first visible item.
     * Use when entering the list from the toolbar (D-Pad DOWN into list).
     */
    fun focusFirstItem() {
        post {
            if (focusedChild != null) return@post
            val lm = layoutManager as? LinearLayoutManager ?: return@post
            val firstPos = lm.findFirstVisibleItemPosition()
                .takeIf { it != NO_POSITION } ?: 0
            for (position in firstPos until (adapter?.itemCount ?: 0)) {
                if (focusItemView(position)) break
            }
        }
    }

    /**
     * Requests focus on the last visible item.
     * Use when entering the message list from the compose bar (D-Pad UP into list).
     */
    fun focusLastItem() {
        post {
            if (focusedChild != null) return@post
            val itemCount = adapter?.itemCount ?: return@post
            if (itemCount == 0) return@post
            scrollToPosition(itemCount - 1)
            post {
                if (focusedChild == null) {
                    for (position in itemCount - 1 downTo 0) {
                        if (focusItemView(position)) break
                    }
                }
            }
        }
    }

    /**
     * Scrolls to and focuses the item at [position].
     * Skips focus restoration if the user has already navigated during the layout delay,
     * unless [force] is true (jumping to a search result).
     */
    fun focusItem(position: Int, force: Boolean = false) {
        if (position < 0) return
        scrollToPosition(position)
        fun tryFocus(attempt: Int) {
            if (!force && focusedChild != null) return
            if (focusItemView(position)) return
            if (attempt < 2) post { tryFocus(attempt + 1) }
        }
        post { tryFocus(0) }
    }

    /** Focuses the actual message bubble, not the non-focusable item wrapper. */
    private fun focusItemView(position: Int): Boolean {
        val itemView = findViewHolderForAdapterPosition(position)?.itemView ?: return false
        return findFocusableDescendant(itemView)?.requestFocus() == true
    }

    private fun findFocusableDescendant(view: View): View? {
        if (view.isShown && view.isFocusable && view.isEnabled) return view
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) {
                findFocusableDescendant(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // Allow ENTER / DPAD_CENTER to trigger click on the focused child
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            return focusedChild?.performClick() == true || super.onKeyDown(keyCode, event)
        }
        return super.onKeyDown(keyCode, event)
    }
}
