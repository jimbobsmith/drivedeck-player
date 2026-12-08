# TV remote: list items (#74)

Part of the TV remote work (#72, see `README.md` in this folder once #72 is merged).

With **Settings → Advanced → "Use experimental new UI"** on, list items (home feeds, search,
channels, playlists, history) are Compose items, one `ComposeView` per RecyclerView row
(`InfoListAdapter` / `LocalItemListAdapter` pick `ComposeInfoItemHolder` /
`ComposeLocalItemHolder` only then; `ThemeHelper.shouldUseExperimentalNewUi` defaults to off).
The default holders are the upstream View items, which already take the remote's focus as one
stop each and are not changed here. On a TV (`DeviceUtils.isTv`) `TvListItems.bind` makes each
item one View-level focus stop:

- the `ComposeView` is focusable and clickable: OK opens the item, a long OK opens its menu;
- its descendants are blocked from focus and the Compose clickable gets `canFocus = false`;
- RecyclerView's own list/grid focus search moves between items, and the focus frame
  (`FocusOverlayView`) draws around the whole item.

Phones and tablets keep the Compose clickable as before. Drag handles of local playlists are not
reachable with a remote (they were not before either).

Field gate (open): JR checks on the Fire TV Stick after a pre-release, with "Use experimental
new UI" turned on (the default items need no check for this change).
