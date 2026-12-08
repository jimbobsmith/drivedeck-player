package org.schabi.newpipe.drivedeck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvFocusRowsTest {

    // The fullscreen player on a 1920 px wide TV, from top to bottom: top bar (quality, speed,
    // queue), second row (Size, captions, mute, sleep), centre buttons, an empty SponsorBlock
    // row, the seek bar, then the fullscreen button.
    private val rows = listOf(
        listOf(1500, 1600, 1700),
        listOf(80, 300, 1600, 1700),
        listOf(560, 960, 1360),
        emptyList(),
        listOf(900),
        listOf(1860),
    )

    @Test
    fun upFromPlayPauseLandsOnTheClosestControlOfTheRowAbove() {
        // play/pause sits at 960: captions (300) and mute (1600) are 660 and 640 away.
        assertEquals(TvFocusRows.Slot(1, 2), TvFocusRows.vertical(rows, 2, 960, -1))
    }

    @Test
    fun downSkipsEmptyRows() {
        assertEquals(TvFocusRows.Slot(4, 0), TvFocusRows.vertical(rows, 2, 960, 1))
    }

    @Test
    fun downFromTheSeekBarReachesTheFullscreenButton() {
        assertEquals(TvFocusRows.Slot(5, 0), TvFocusRows.vertical(rows, 4, 900, 1))
    }

    @Test
    fun noRowBeyondTheTopOrBottomKeepsTheFocus() {
        assertNull(TvFocusRows.vertical(rows, 0, 1600, -1))
        assertNull(TvFocusRows.vertical(rows, 5, 1860, 1))
        assertNull(TvFocusRows.vertical(listOf(listOf(10), emptyList()), 0, 10, 1))
    }

    @Test
    fun leftAndRightStayInTheRowAndStopAtItsEnds() {
        val centre = rows[2]
        assertEquals(0, TvFocusRows.horizontal(centre, 1, -1))
        assertEquals(2, TvFocusRows.horizontal(centre, 1, 1))
        assertNull(TvFocusRows.horizontal(centre, 0, -1))
        assertNull(TvFocusRows.horizontal(centre, 2, 1))
    }

    @Test
    fun aTieGoesToTheLeftControl() {
        assertEquals(0, TvFocusRows.nearest(listOf(100, 300), 200))
    }

    @Test(expected = IllegalArgumentException::class)
    fun directionMustBeOneStep() {
        TvFocusRows.vertical(rows, 2, 960, 2)
    }

    @Test
    fun aFreshPressAlwaysSeeks() {
        assertTrue(TvSeekThrottle.shouldSeek(repeatCount = 0, nowMs = 1_000, lastSeekMs = 990))
    }

    @Test
    fun aHeldKeySeeksAtMostFiveTimesASecond() {
        assertFalse(TvSeekThrottle.shouldSeek(repeatCount = 3, nowMs = 1_150, lastSeekMs = 1_000))
        assertTrue(TvSeekThrottle.shouldSeek(repeatCount = 4, nowMs = 1_200, lastSeekMs = 1_000))
    }
}
