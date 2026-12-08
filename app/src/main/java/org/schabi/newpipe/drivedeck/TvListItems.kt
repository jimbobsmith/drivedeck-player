package org.schabi.newpipe.drivedeck

import android.view.ViewGroup
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.ComposeView
import org.schabi.newpipe.util.DeviceUtils

/**
 * DriveDeck #74: list items as single remote focus stops on a TV.
 *
 * Each list item is a [ComposeView] in a RecyclerView. With a remote, the focus had to cross from
 * the RecyclerView into every item's own Compose focus system and back, could land on the view
 * without a focused Compose node (OK then did nothing), and the focus frame only follows the
 * View focus. On a TV the item is made one View-level focus stop instead: the ComposeView takes
 * the focus and the clicks, its content takes none. Phones and tablets are left unchanged.
 */
object TvListItems {

    /**
     * Binds [onClick] and [onLongClick] to [view] on a TV and returns the modifier that keeps the
     * item's Compose clickable out of the focus order; returns a plain [Modifier] elsewhere.
     * Call it on every bind: a recycled view gets the new item's actions.
     */
    @JvmStatic
    fun bind(view: ComposeView, onClick: () -> Unit, onLongClick: (() -> Unit)?): Modifier {
        if (!DeviceUtils.isTv(view.context)) {
            return Modifier
        }
        view.isFocusable = true
        view.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        view.setOnClickListener { onClick() }
        if (onLongClick != null) {
            view.setOnLongClickListener {
                onLongClick()
                true
            }
        } else {
            view.setOnLongClickListener(null)
            view.isLongClickable = false
        }
        return Modifier.focusProperties { canFocus = false }
    }
}
