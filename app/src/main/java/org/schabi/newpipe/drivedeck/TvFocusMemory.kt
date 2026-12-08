package org.schabi.newpipe.drivedeck

import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference

/**
 * DriveDeck #76: the list tile that opened the player gets the remote's focus back when the
 * player closes, so Back on the TV lands where the user left off instead of on the first view
 * of the list (or the menu button).
 */
object TvFocusMemory {

    private var remembered: WeakReference<View>? = null

    /** Remembers [focused] when it is inside [container] (the main fragment holder). */
    @JvmStatic
    fun remember(focused: View?, container: ViewGroup) {
        if (focused != null && focused !== container && isInside(focused, container)) {
            remembered = WeakReference(focused)
        }
    }

    /**
     * Gives the focus back to the remembered view when it is still shown inside [container].
     * Returns false when there is nothing to restore; the caller then focuses as before.
     */
    @JvmStatic
    fun restore(container: ViewGroup): Boolean {
        val view = remembered?.get() ?: return false
        remembered = null
        if (!view.isAttachedToWindow || !view.isShown || !isInside(view, container)) {
            return false
        }
        return view.requestFocus()
    }

    private fun isInside(view: View, container: ViewGroup): Boolean {
        var parent = view.parent
        while (parent is View) {
            if (parent === container) {
                return true
            }
            parent = parent.parent
        }
        return false
    }
}
