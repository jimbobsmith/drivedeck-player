# TV remote: list items (#74)

Part of the TV remote work (#72, see `README.md` in this folder).

Upstream PipePipe v5.7.0 removed the experimental Compose list UI ("Use experimental new UI"), so
every list (home feeds, search, channels, playlists, history) now uses the upstream View items.
Those already take the remote's focus as one stop each: OK opens the item, a long OK opens its
menu, and the focus frame (`FocusOverlayView`) draws around the whole item.

DD's `TvListItems` helper, which made each Compose item a single View-level focus stop, went with
the Compose holders in the v5.7.0 merge. Nothing replaces it because nothing needs to.

Field gate (open): JR checks list focus on the Fire TV Stick after a pre-release.
