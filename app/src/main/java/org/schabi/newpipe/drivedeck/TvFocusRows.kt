package org.schabi.newpipe.drivedeck

import kotlin.math.abs

/**
 * Remote (D-pad) focus moves in the TV player, kept free of Android views so they can be tested.
 *
 * The player controls are laid out as rows from top to bottom. Each row is given as the
 * horizontal centres of the controls a remote can land on right now (hidden or disabled
 * controls are left out by the caller), sorted from left to right. An empty row is skipped.
 *
 * The rules keep every press predictable:
 * - UP/DOWN go to the nearest row above/below that has a control, picking the control whose
 *   centre is closest to the one that had the focus (ties go to the left one).
 * - LEFT/RIGHT stay inside the row and stop at its ends; they never wrap or jump rows.
 */
object TvFocusRows {

    /** A position in [rows]: row index from the top, then index from the left. */
    data class Slot(val row: Int, val column: Int)

    /**
     * The control to focus when moving vertically, or null when there is no row with a
     * control in that direction (the focus then stays where it is).
     *
     * @param direction -1 for UP, +1 for DOWN
     */
    fun vertical(rows: List<List<Int>>, fromRow: Int, fromCenterX: Int, direction: Int): Slot? {
        require(direction == -1 || direction == 1) { "direction must be -1 or +1" }
        var row = fromRow + direction
        while (row in rows.indices) {
            val candidates = rows[row]
            if (candidates.isNotEmpty()) {
                return Slot(row, nearest(candidates, fromCenterX))
            }
            row += direction
        }
        return null
    }

    /**
     * The control to focus when moving horizontally inside [row], or null at the row's end.
     *
     * @param direction -1 for LEFT, +1 for RIGHT
     */
    fun horizontal(row: List<Int>, fromColumn: Int, direction: Int): Int? {
        require(direction == -1 || direction == 1) { "direction must be -1 or +1" }
        val next = fromColumn + direction
        return if (next in row.indices) next else null
    }

    /** Index of the centre closest to [x]; the left one wins a tie. */
    fun nearest(centers: List<Int>, x: Int): Int {
        require(centers.isNotEmpty()) { "centers must not be empty" }
        var best = 0
        for (i in 1 until centers.size) {
            if (abs(centers[i] - x) < abs(centers[best] - x)) {
                best = i
            }
        }
        return best
    }
}

/**
 * Holding LEFT/RIGHT on a remote repeats the key about 20 times a second. Seeking on every
 * repeat would ask the stream for a new position faster than it can load one, so a held key
 * seeks at most once per [REPEAT_INTERVAL_MS]. A fresh press always seeks.
 */
object TvSeekThrottle {
    const val REPEAT_INTERVAL_MS = 200L

    fun shouldSeek(repeatCount: Int, nowMs: Long, lastSeekMs: Long): Boolean =
        repeatCount == 0 || nowMs - lastSeekMs >= REPEAT_INTERVAL_MS
}
