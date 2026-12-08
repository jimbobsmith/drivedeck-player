# TV remote: Back from a fullscreen video (#76)

Part of the TV remote work (#72). JR decided on 2026-12-08: on a TV, Back while a video plays
fullscreen returns to the list the video was opened from, like the YouTube TV app.

- First Back hides the player controls when they are shown (#73).
- Back with the controls hidden: the video pauses, leaves fullscreen and the player sheet is
  hidden, which stops the player as its close button does. The video page (small player above
  the description and related videos) is skipped.
- The focus returns to the tile that opened the video (`TvFocusMemory`, remembered in
  `NavigationHelper.openVideoDetailFragment` and again when the player sheet takes the focus),
  or to the list as before when that tile is gone or its list changed while the player was open
  (the watch history moves the video just played to the top, rebinding the rows).

Phones and tablets keep the upstream behavior (Back leaves fullscreen to the video page).

Field gate (open): JR checks on the Fire TV Stick after a pre-release.
