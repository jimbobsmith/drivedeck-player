# TV remote (Fire TV, Android TV)

Issue #72. DD PipePipe already had a TV launcher entry (`LEANBACK_LAUNCHER`, `mipmap/tv_banner`)
and the upstream focus frame. This work makes the main video player usable with a remote.
Everything here is gated on `DeviceUtils.isTv`; phones and tablets keep the upstream behavior.

## Player (PR for #72)

| Where the focus is | Key | Result |
| --- | --- | --- |
| Fullscreen, controls hidden | LEFT / RIGHT | Seek back / forward by the seek duration setting, then show the controls on the seek bar |
| Fullscreen, controls hidden | OK | Play / pause, show the controls on play/pause |
| Fullscreen, controls hidden | UP / DOWN | Show the controls on play/pause |
| Controls shown | UP / DOWN | Move between the fixed rows: top bar, second row (Size, captions, mute, sleep), previous/play/next, SponsorBlock skip, seek bar, fullscreen button |
| Controls shown | LEFT / RIGHT | Move inside the row, stopping at its ends |
| Seek bar | LEFT / RIGHT | Seek right away (held: at most 5 seeks a second) |
| Seek bar | OK | Play / pause |
| Controls shown | BACK | Hide the controls |
| Small player on the video page | OK | Open fullscreen |
| Video page under the small player | any | Left to the page (the player no longer takes the focus) |

Other TV changes:

- Videos open straight to fullscreen; the "Start main player in fullscreen" setting is hidden.
- The second control row is always shown (no expand arrow). Share, open in browser and the
  screen lock button are hidden: nothing on a TV can use them.
- Clicking a control keeps the controls up for 7 s instead of hiding them at once, so the
  focus does not vanish with them.
- When the controls fade out, the focus rests on an invisible view over the player
  (`R.id.tv_focus_parking`) instead of falling to a view behind the video.
- The focus frame is 3 dp white with a dark inner line (was 2 px white), and is no longer
  left behind where a hidden view used to be.

Code: `player/TvRemoteController.kt`, `drivedeck/TvFocusRows.kt` (tested by
`TvFocusRowsTest`), small hooks in `PlayerGestureController`, `PlayerControlsVisibilityController`,
`PlayerLayoutController`, `VideoDetailFragment`, `PlayerHelper`, `AdvancedSettingsFragment` and
`FocusOverlayView`. Hooks are one call each to keep upstream merges small.

Field gate (open): check on JR's Fire TV Stick after a pre-release.

## Next

- Home and lists: visible focus on video tiles, first tile focused, toolbar → tabs → grid order.
- Video page: Play first, predictable order through the description and related videos.
