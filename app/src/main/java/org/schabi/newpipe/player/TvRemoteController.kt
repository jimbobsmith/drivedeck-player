package org.schabi.newpipe.player

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.RelativeLayout
import org.schabi.newpipe.R
import org.schabi.newpipe.drivedeck.TvFocusRows
import org.schabi.newpipe.drivedeck.TvSeekThrottle
import org.schabi.newpipe.util.DeviceUtils

/**
 * DriveDeck: the main video player driven by a TV remote (Fire TV, Android TV), issue #72.
 *
 * Only active on a TV ([DeviceUtils.isTv]); phones and tablets keep the upstream behavior.
 *
 * - The player never takes a key, or the focus, while the focus is on the page around an inline
 *   player. Inline, the video is one focus stop and OK opens it fullscreen.
 * - In fullscreen with the controls hidden: LEFT/RIGHT seek, OK plays/pauses, UP/DOWN show the
 *   controls on play/pause.
 * - With the controls shown, the arrows move along fixed rows (see [TvFocusRows]) instead of
 *   Android's nearest-view search, which jumped between the top bar and the centre buttons.
 * - When the controls hide, the focus is parked on an invisible view that covers the player, so
 *   it never falls to a view behind the fullscreen video.
 * - LEFT/RIGHT on the seek bar seek right away (the stock seek bar only moved its thumb and
 *   waited for OK).
 */
class TvRemoteController(private val player: Player) {

    private var parkingView: View? = null
    private var lastSeekMs = 0L

    val isActive: Boolean
        get() = DeviceUtils.isTv(player.context)

    /**
     * Applies the TV layout of the main video player. Called after the upstream layout code set
     * the visibility of the controls for the selected player type.
     */
    fun applyLayout() {
        if (!isActive) {
            return
        }
        val binding = player.binding
        val video = player.videoPlayerSelected()
        ensureParkingView().isFocusable = video
        if (!video) {
            return
        }

        // Size, captions, mute and sleep timer stay in sight: no expand arrow to find first.
        binding.moreOptionsButton.visibility = View.GONE
        binding.secondaryControls.animate().cancel()
        binding.secondaryControls.alpha = 1f
        binding.secondaryControls.translationY = 0f
        binding.secondaryControls.visibility = View.VISIBLE
        // Nothing on a TV takes a shared link, and a web page of the video is no use there.
        binding.share.visibility = View.GONE
        binding.openInBrowser.visibility = View.GONE
        // The top bar is focusable as a whole so a finger can drag it; a remote must not stop on it.
        binding.topControls.isFocusable = false
        // Text buttons are only focusable through the API 26 "auto" default; make it explicit.
        listOf(
            binding.resizeTextView, binding.captionTextView, binding.qualityTextView,
            binding.playbackSpeed, binding.audioTrackTextView, binding.playbackLiveSync,
            // SponsorBlock skip/unskip are clickable layouts without a focusable attribute.
            binding.skipButton, binding.unskipButton
        ).forEach { it.isFocusable = true }

        binding.playbackSeekBar.setOnKeyListener { _, keyCode, event ->
            onSeekBarKey(keyCode, event)
        }
    }

    /**
     * Handles a key the focused view did not use. Returns true when the key was used here.
     */
    fun onKeyDown(keyCode: Int): Boolean {
        if (!player.videoPlayerSelected()) {
            return false
        }
        val binding = player.binding
        val fullscreen = player.isFullscreen
        if (!fullscreen && !binding.root.hasFocus()) {
            // The focus is on the page around the inline player: never take it from there.
            return false
        }
        if (player.isQueueVisible || player.areSegmentsVisible()) {
            // The play queue and chapter lists move the focus by themselves.
            return false
        }
        if (binding.chatPanel.hasFocus()) {
            return onChatPanelKey(keyCode)
        }

        val controlsVisible = player.isControlsVisible
        val focusInControls = controlsVisible && focusedRow(rows()) >= 0

        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (controlsVisible) {
                    player.hideControls(0L, 0L)
                    return true
                }
                return false
            }

            KeyEvent.KEYCODE_SPACE -> {
                player.playPause()
                showControlsOn(binding.playPauseButton)
                return true
            }

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (focusInControls && !binding.playbackSeekBar.isFocused) {
                    // A focused control that did not use OK (a disabled one): keep the controls.
                    restartHideTimer()
                    return true
                }
                if (!fullscreen) {
                    // OK on the inline video opens it fullscreen.
                    player.changeFullscreen(true)
                    return true
                }
                if (player.currentState.isBlocked) {
                    return true
                }
                player.playPause()
                showControlsOn(
                    if (binding.playbackSeekBar.isFocused) binding.playbackSeekBar
                    else binding.playPauseButton
                )
                return true
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                if (focusInControls) {
                    moveHorizontally(direction)
                    restartHideTimer()
                    return true
                }
                if (!fullscreen) {
                    return false
                }
                if (!player.currentState.isBlocked) {
                    seek(direction)
                }
                // Show where the seek went; further presses keep seeking on the bar.
                showControlsOn(binding.playbackSeekBar)
                return true
            }

            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                if (focusInControls) {
                    val moved = moveVertically(direction)
                    restartHideTimer()
                    // Inline, a press past the top or bottom row leaves the player for the page.
                    return moved || fullscreen
                }
                if (!fullscreen) {
                    return false
                }
                showControlsOn(binding.playPauseButton)
                return true
            }

            else -> return false
        }
    }

    /**
     * The controls are about to fade out. A focused control would lose the focus when it is
     * gone and Android would give it to the first focusable view in the window, which is behind
     * the fullscreen player. Park it on the player instead.
     */
    fun onControlsHiding() {
        if (!isActive || !player.videoPlayerSelected()) {
            return
        }
        if (player.binding.playbackControlRoot.hasFocus()) {
            ensureParkingView().requestFocus()
        }
    }

    /**
     * Puts the focus on the player after it went fullscreen: on play/pause when the controls
     * are shown, otherwise on the parking view, so the next press is handled by the player.
     */
    fun focusPlayer() {
        if (!isActive || !player.videoPlayerSelected()) {
            return
        }
        if (player.isControlsVisible) {
            player.binding.playPauseButton.requestFocus()
        } else {
            ensureParkingView().requestFocus()
        }
    }

    /**
     * Whether a playback state change (playing, paused) may move the focus to play/pause, as the
     * upstream player does in fullscreen. On a TV only when the controls are shown and no control
     * holds the focus: otherwise buffering after a seek pulled the focus off the seek bar or the
     * button the user was on, and a hidden play/pause cannot take it anyway.
     */
    fun allowsPlayPauseFocusOnStateChange(): Boolean {
        if (!isActive || !player.videoPlayerSelected()) {
            return true
        }
        return player.isControlsVisible && !player.binding.playbackControlRoot.hasFocus()
    }

    /** Whether a click on a control should keep the controls up for the remote's longer delay. */
    fun keepsControlsAfterClick(): Boolean = isActive && player.videoPlayerSelected()

    private fun onSeekBarKey(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) {
            return false
        }
        if (event.action == KeyEvent.ACTION_DOWN && !player.currentState.isBlocked) {
            val now = SystemClock.uptimeMillis()
            if (TvSeekThrottle.shouldSeek(event.repeatCount, now, lastSeekMs)) {
                seek(if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
            }
            restartHideTimer()
        }
        // Used on both DOWN and UP, so the stock seek bar never starts its own "drag".
        return true
    }

    private fun seek(direction: Int) {
        lastSeekMs = SystemClock.uptimeMillis()
        if (direction < 0) {
            player.fastRewind()
        } else {
            player.fastForward()
        }
    }

    private fun onChatPanelKey(keyCode: Int): Boolean {
        // The chat list swallows the keys it can't use itself, which traps the focus there:
        // LEFT/RIGHT/CENTER leave the panel, UP/DOWN keep scrolling the list.
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> false
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER -> {
                showControlsOn(player.binding.playPauseButton)
                true
            }
            else -> false
        }
    }

    private fun showControlsOn(target: View) {
        // Show first: a view inside the hidden (GONE) controls cannot take the focus.
        player.showControlsThenHide()
        player.showSystemUIPartially()
        if (!target.requestFocus()) {
            player.binding.playPauseButton.requestFocus()
        }
    }

    private fun restartHideTimer() {
        player.hideControls(
            Player.DEFAULT_CONTROLS_DURATION.toLong(),
            Player.DPAD_CONTROLS_HIDE_TIME.toLong()
        )
    }

    private fun moveVertically(direction: Int): Boolean {
        val rows = rows()
        val from = focusedRow(rows)
        if (from < 0) {
            return false
        }
        val focused = player.binding.root.findFocus() ?: return false
        val slot = TvFocusRows.vertical(
            rows.map { row -> row.map(::centerX) }, from, centerX(focused), direction
        ) ?: return false
        return rows[slot.row][slot.column].requestFocus()
    }

    private fun moveHorizontally(direction: Int) {
        val rows = rows()
        val row = focusedRow(rows)
        if (row < 0) {
            return
        }
        val focused = player.binding.root.findFocus() ?: return
        val column = rows[row].indexOfFirst { it === focused || isAncestor(it, focused) }
        if (column < 0) {
            return
        }
        val next = TvFocusRows.horizontal(rows[row].map(::centerX), column, direction) ?: return
        rows[row][next].requestFocus()
    }

    /** The control rows from top to bottom, each holding the controls a remote can use now. */
    private fun rows(): List<List<View>> {
        val binding = player.binding
        return listOf(
            focusables(binding.primaryControls),
            focusables(binding.secondaryControls),
            listOf(binding.playPreviousButton, binding.playPauseButton, binding.playNextButton),
            listOf(binding.skipButton, binding.unskipButton),
            listOf(binding.playbackSeekBar),
            listOf(binding.playbackLiveSync, binding.screenRotationButton),
        ).map { row -> row.filter(::usable).sortedBy(::centerX) }
    }

    private fun focusedRow(rows: List<List<View>>): Int {
        val focused = player.binding.root.findFocus() ?: return -1
        return rows.indexOfFirst { row ->
            row.any { it === focused || isAncestor(it, focused) }
        }
    }

    private fun focusables(group: ViewGroup): List<View> {
        val views = ArrayList<View>()
        group.addFocusables(views, View.FOCUS_DOWN)
        return views
    }

    private fun usable(view: View): Boolean =
        view.isShown && view.isFocusable && view.isEnabled && view.alpha > 0f &&
            view.width > 0 && view.height > 0

    private fun isAncestor(ancestor: View, view: View): Boolean {
        if (ancestor !is ViewGroup) {
            return false
        }
        var parent = view.parent
        while (parent is View) {
            if (parent === ancestor) {
                return true
            }
            parent = parent.parent
        }
        return false
    }

    private fun centerX(view: View): Int {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return location[0] + view.width / 2
    }

    /**
     * An invisible view over the whole player that holds the focus while the controls are hidden.
     * It is behind every other child, takes no touches and is drawn as nothing; in fullscreen the
     * focus frame skips it (see FocusOverlayView).
     */
    private fun ensureParkingView(): View {
        parkingView?.let { return it }
        val root = player.binding.root
        val view = View(player.context).apply {
            id = R.id.tv_focus_parking
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(
            view, 0,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        parkingView = view
        return view
    }
}
