package org.schabi.newpipe.drivedeck

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import org.schabi.newpipe.R
import java.lang.ref.WeakReference

/**
 * DriveDeck #76: the list tile that opened the player gets the remote's focus back when the
 * player closes, so Back on the TV lands where the user left off instead of on the first view
 * of the list (or the menu button).
 *
 * A RecyclerView may rebind the remembered row to another item while the player is open (the
 * watch history moves the video just played to the top). Any change to the list's adapter after
 * the tile was remembered therefore drops it, and the caller focuses the list as before.
 */
object TvFocusMemory {

    private var remembered: WeakReference<View>? = null
    private var watched: WeakReference<RecyclerView.Adapter<*>>? = null
    private var listChanged = false

    private val observer = object : RecyclerView.AdapterDataObserver() {
        override fun onChanged() = markChanged()
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = markChanged()
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) =
            markChanged()
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = markChanged()
        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = markChanged()
        override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) =
            markChanged()
    }

    private fun markChanged() {
        listChanged = true
    }

    /**
     * Remembers the focused view of [activity] when it is inside the main fragment holder. Called
     * when a video is opened, before the player sheet takes the focus.
     */
    @JvmStatic
    fun rememberListFocus(activity: Activity) {
        val container = activity.findViewById<View>(R.id.fragment_holder) as? ViewGroup ?: return
        remember(activity.currentFocus, container)
    }

    /** Remembers [focused] when it is inside [container] (the main fragment holder). */
    @JvmStatic
    fun remember(focused: View?, container: ViewGroup) {
        if (focused == null || focused === container || !isInside(focused, container)) {
            return
        }
        if (remembered?.get() === focused) {
            return // the same tile again: keep watching its list from the first time
        }
        forget()
        remembered = WeakReference(focused)
        listChanged = false
        val adapter = recyclerViewOf(focused)?.adapter
        if (adapter != null) {
            adapter.registerAdapterDataObserver(observer)
            watched = WeakReference(adapter)
        }
    }

    /**
     * Gives the focus back to the remembered view when it is still shown inside [container] and
     * its list did not change. Returns false when there is nothing to restore; the caller then
     * focuses as before.
     */
    @JvmStatic
    fun restore(container: ViewGroup): Boolean {
        val view = remembered?.get()
        val changed = listChanged
        forget()
        if (view == null || changed || !view.isAttachedToWindow || !view.isShown
            || !isInside(view, container)
        ) {
            return false
        }
        return view.requestFocus()
    }

    private fun forget() {
        watched?.get()?.let { adapter ->
            try {
                adapter.unregisterAdapterDataObserver(observer)
            } catch (e: IllegalStateException) {
                // not registered any more
            }
        }
        watched = null
        remembered = null
        listChanged = false
    }

    private fun recyclerViewOf(view: View): RecyclerView? {
        var parent = view.parent
        while (parent is View) {
            if (parent is RecyclerView) {
                return parent
            }
            parent = parent.parent
        }
        return null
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
