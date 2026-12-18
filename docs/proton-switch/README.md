# Switch the Proton VPN server when YouTube blocks the video

When YouTube blocks the address DD PipePipe plays from, DD PipePipe can ask the Proton API client on the same device (the Fire TV app from `jimbobsmith/protonvpn-linux-ui`, `firetv/`) for a Quick switch, wait until the new tunnel is up, and continue the video at the same position. The user sees each step on the player.

DD PipePipe never chooses a server, holds Proton credentials, or changes Proton settings. The Proton app chooses the server: its oldest last-connected favorite that is not the current one.

## Setting

**Settings → Player → When YouTube blocks the video**

| Choice | What happens |
| --- | --- |
| Switch automatically (default) | The player shows "Proton VPN is switching…", waits for the new tunnel, then continues the video. At most 2 automatic switches per video and 4 in 15 minutes; after that it says switching is paused and shows the usual error. |
| Ask me first | The player shows "YouTube blocked this video. Switch to another favorite Proton VPN server and continue the video?" with **Switch and continue** (focused for the D-pad) and **Not now**. |
| Do nothing | The player's own error handling runs as before. |

Below it, **Proton VPN app** says whether the Proton app was found, and **Switch server now** appears only when it can be asked.

A block is YouTube's bot check (the extractor's `AntiBotException` or "Sign in to confirm"), or HTTP 429 or 403 on a stream. Other failures do not count, because a new address would not fix them. On the video page (before playback), an IP block adds **Switch server and retry** to the error panel, and starts by itself in automatic mode.

## The request

| | |
| --- | --- |
| Request | Explicit broadcast `com.jimbobsmith.protonapi.firetv.QUICK_SWITCH` to the Proton package |
| Permission | `com.jimbobsmith.protonapi.firetv.permission.QUICK_SWITCH` (normal, defined by the Proton app) |
| Result | Broadcast `com.jimbobsmith.protonapi.firetv.QUICK_SWITCH_RESULT`, extras `ok` (boolean) and `message` (string), sent only to holders of the permission |
| Wait | Up to 10 minutes. No answer is reported as "did not answer", not as a failure. |

`ok` is true only when the new tunnel is up. A second block while a switch runs waits for the same answer, so two players never stack switches. After a switch, cached stream URLs are dropped (they belong to the old address) and the play queue is reloaded at the saved position.

Code: `drivedeck/ProtonBlockPolicy.kt` (rules, JVM-tested), `drivedeck/ProtonQuickSwitch.kt` (the request), `player/PlayerProtonSwitch.kt` (player status and resume), `error/ErrorResolver.kt` (marks the block, JVM-tested) and `error/ErrorPanelHelper.kt` (video page).

### Install order

Android grants a `normal` custom permission only to apps installed or updated after the app that defines it. If DD PipePipe was installed before the Proton app, the setting says so and asks the user to reinstall or update DD PipePipe once. The Proton project has been asked to replace the permission with a reply target and a caller allowlist.

## Fresh YouTube identity on the new address

When the Proton app reports a switch (`Result.Switched`), `ProtonQuickSwitch` runs `YoutubeIdentityReset` before it tells the player or the video page, so the first request on the new address is already clean. It covers the player, the video page and **Switch server now** alike.

| Forgotten | Why |
| --- | --- |
| The global PO token minter (`LocalDomPoTokenProvider.resetForNewAddress()`), including one still starting up | It is bound to the visitor data YouTube gave the old address; a new one fetches fresh visitor data from YouTube's home page |
| Cookies from solved CAPTCHA and other site checks (`ChallengeCookies`, every site; plus the pre-5.6 `recaptcha_cookies_key` preference) | Sent with every request to that site, and earned on the old address |
| Resolved stream info (`InfoCache`) | Its URLs belong to the old address |

**Never touched:** the YouTube sign-in (`youtube_cookies_key` and its PO token), restricted mode, subscriptions, history, playlists and all other settings. A signed-in user stays signed in; the account is their identity then, and resetting could only log them out.

DD PipePipe keeps no other YouTube identity. Requests carry only explicit cookies (the downloader has no cookie jar), the extractor holds no visitor id between requests, and the WebView runtime that mints tokens has network loads blocked and DOM storage off. A step that fails is logged and the others still run.

Tests: `YoutubeIdentityResetTest` (JVM). Not proven: a real block and switch on a Fire TV (field gate in #56).

## YouTube identity history

**Settings → Player → YouTube identity history** keeps, on this device only, what happened to the YouTube identity (`drivedeck/YoutubeIdentityHistory.kt` rules, JVM-tested; `drivedeck/YoutubeIdentityLog.kt` file and hooks; `settings/YoutubeIdentityHistoryFragment.kt` screen).

| Event | Recorded when | Holds |
| --- | --- | --- |
| Block | The bot check (video page or player), or HTTP 429/403 on a stream, whatever the setting | Kind, video id, server, address, time since the last switch, visitor hash |
| Switch | Every Quick switch DD PipePipe asked for, once however many players waited | Result, automatic or asked by the user, from server/address, to server (from the Proton message, which the Fire TV app's result has no field for), how long it took, the message |
| Reset | After each switch | Steps that failed (CAPTCHA cookie, stream cache, PO token minter) |
| Token | The PO token minter is ready (visitor hash, client version, binding), rejected by YouTube, dropped after a switch, expired, or failed to start | Action, visitor hash, message |
| Play | A YouTube video started playing, once per load | Video id, server, address, visitor hash of the minter |

The address is the one YouTube wrote into its own stream links (`ip=`), so no third party is asked. If the address changes without a switch (VPN changed by hand), the server and switch time are forgotten rather than guessed.

**Never stored:** visitor ids, PO tokens, cookies, the YouTube sign-in. Only the first 8 hex digits of a SHA-256 hash of the visitor id, enough to see when it changed. Every event type has a fixed field list (`sanitize`). The file is `dd-youtube-identity-history.json` in the app's private files, keeps the newest 500 events, and is not part of settings export or media sync.

**The screen**, status first: where the device is now and how that address has done; one row per address with a verdict (✓ Good: 3+ plays, never blocked; ▲ Blocked before; ✕ Blocked in the last day, nothing played since; ○ Not enough plays), plays, blocks, share that worked, median time from a switch to the first block, last block; then the newest 100 events; then **Clear history** (asks first), only when there is history. Every row can take D-pad focus, so a Fire TV remote scrolls through all of it.

**"IP reputation".** YouTube publishes no reputation for addresses, and generic reputation services only say "VPN / data centre", which is true of every Proton server. This record is the practical answer.

**Next: tell the Proton app.** A paste-ready request asks the Proton API Clients project for a current-server query (with the exit address), `server` in the Fire TV result, and a `report` request so players can say "YouTube blocked this server" and Quick switch ranks it lower. The players will send reports only to a Proton app that lists `report` in its capabilities.

## Testing without a VPN

`tools/proton-mock` is a stand-in APK (`com.drivedeck.protonmock`) that answers the same broadcast. Only debug builds of DD PipePipe look for it. It defines the same permission, so install it only on a device or emulator without the real Proton app, and install it **before** DD PipePipe.

```sh
./gradlew :proton-mock:assembleDebug :app:assembleDebug
adb install tools/proton-mock/build/outputs/apk/debug/proton-mock-debug.apk
adb install app/build/outputs/apk/debug/DriveDeckPlayer_*-x86_64-debug.apk

# Choose how the stand-in answers: ok | fail | no-favorites | never (delay in ms, at most 8000)
adb shell am broadcast -n com.drivedeck.protonmock/.ControlReceiver \
  -a com.drivedeck.protonmock.SET --es scenario ok --ei delay 3000

adb logcat -s ProtonMock ProtonQuickSwitch
```

Then open **Settings → Player** and choose **Switch server now**. The stand-in logs the request, and the summary shows the answer ("Switched. CA#202", the failure message, or for `never` "Proton VPN is switching…" until the 10-minute wait ends with "did not answer").

## What is not proven yet

- A real Fire TV with the real Proton app and a real YouTube block.
- That the reloaded stream plays from the new address on the first try. The emulator run proves the request, the answer and the UI, not the network.
