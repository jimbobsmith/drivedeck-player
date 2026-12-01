# PipePipe Android media sync (#17)

Named subscription profiles and the independent encrypted profile opt-in are
documented in [PROFILES.md](PROFILES.md) (issue #32).

The maintainer approved merging platform PR #28 and continuing actual FreeTube/PipePipe integration on 2026-10-19. This accepts the local contract implementation direction, not an independent security audit or hosted-production claim. This branch starts from player main `27e5c39dd75bf962a26bdde190e577d127913d47`; integrated platform service baseline is `a032d084b23aacdf5a503e343e034ea8acade6b2`. Desktop application work is desktop #4; the cross-client service remains platform #27 and parent drivedeckg#244.

## Use

Settings → Personal media sync is opt-in. Signing in with a code also turns on playlists/Watch Later/history and profile sync and starts automatic sync (see below); **Sync now** stays available. The usual way in is **Sign in with a code** (#42): in the sync portal select **Connect a device**, then enter the service address, the one-time code and a device name. `MediaSyncConnect` derives a lookup ID, proof and wrap key from the code (HKDF-SHA-256, `media-sync.v1/…`), sends only the lookup ID, proof and name to `POST /v1/connect` without following redirects, unwraps the library keys and hands the same config an enrollment file holds to `MediaSyncSecrets`. Only HTTPS addresses are accepted, plus literal `127.0.0.1` HTTP for tests. Codes work once and expire after 10 minutes; the format is defined in [platform connect codes](https://github.com/jimbobsmith/drivedeck-platform/blob/main/docs/media-sync/CONNECT_CODES.md) (platform #53), and `app/src/test/resources/media-sync-connect-code-vector.json` is the shared vector checked by `MediaSyncConnectTest`.

Alternatively, select an owner-created **protected enrollment** file with Android's document picker and enter its passphrase; credentials/library keys are protected by Android Keystore and a no-backup atomic ciphertext file. No storage permission or provider credential is added; automatic sync uses WorkManager (see below). Sync requires Android 8+ for the pinned PBKDF2-HMAC-SHA256 format; ordinary PipePipe behavior retains its existing minimum SDK. Import does not imply a completed sync. Select **Sync now** on each device to exchange the library metadata.

Create one owner recovery file and a distinct per-device credential/bundle using the desktop owner-side tool documented in [desktop media-sync guide](https://github.com/jimbobsmith/drivedeck-desktop/blob/main/docs/fork/media-sync/README.md). Bundle crypto uses 600,000 PBKDF2-SHA256 iterations, a random 16-byte salt, AES-256-GCM with random 12-byte nonce and appended 16-byte tag, canonical unpadded base64url and `drivedeck.media-sync.enrollment.v1` UTF-8 AAD. Passphrases are 12..128 printable ASCII characters for deterministic cross-runtime encoding. This is a pinned interoperable format, not an audited password-strength claim. The service never receives library keys or the passphrase. Keep the protected recovery file and passphrase privately/offline; the server cannot recover lost client keys. Compromised library keys require a new owner/key namespace and explicit migration, not just token revocation.

The importer confirms enrollment, and the sync settings expose pending/offline, conflict and restored-service states. Both clients preserve deliberate rewinds. Conflicts require explicit bulk selection of this device's or the service's versions, except resume positions (#54): a resume conflict means two devices played the same video between syncs, and the same sync re-sends this device's checkpoint on top of the newer remote revision, so the device used last wins and automatic sync does not stop. Disconnect explicitly forgets enrollment/sync metadata while retaining normal subscriptions and local history/state; server token revocation is a separate operator action. Lost Keystore access is an error, not a reason to silently create replacement keys over existing state. See [Android Keystore](https://developer.android.com/privacy-and-security/keystore) for platform protection semantics; no new account/Google runtime is used.

## Actual application mapping

The adapter reads/writes the app's real default Room database through its existing DAOs. Canonical service-0 YouTube channel/video URLs map to encrypted stable IDs, and StreamStateEntity.progressMillis remains integer milliseconds. Each device resolves its own stream UID locally. Incoming unknown subscriptions initially show the channel ID; unknown video checkpoints create a minimal local StreamEntity plus StreamStateEntity. They do not create a fictitious watch-history event, fetch a provider catalogue through the server, or require a provider account. Existing metadata stays intact; normal channel/video extraction can hydrate details when the user opens them.

The ordinary HistoryRecordManager lookup resolves the imported progress from the canonical URL/local UID, and the existing player continues to apply its short/finished/resume preferences on normal opening. No play/seek command or live queue is synchronized. Existing DD media-session/phone authority is unchanged. Titles/thumbnails, resolved/signed URLs, cookies, OS/output preferences, local paths and keys never enter portable metadata. Full history/settings/playlists, background periodic sync, Android TV/device field validation and richer metadata hydration are later slices.

## Persistence, migration and limits

Room schema 901→902 adds only `dd_media_sync(id, body)` and an additive migration; existing app tables and upstream extractor pin stay intact. `body` holds a local baseline, durable mutation intents/wires, remote revisions, cursors and conflict state, not credentials or library keys. Logical local edits come from the already durable application database; manual sync captures changes before network and again inside the pull transaction to preserve edits made while HTTP was in flight. Pending intent plus baseline commit atomically, and pulled subscription/progress changes plus cursor commit in **one Room transaction**. No network request holds that transaction. Process termination before acknowledgement retries the exact saved mutation ID/wire. Reopening with different keys/owner/device fails closed.

Causal bases are frozen when an intent is captured; consecutive local edits acknowledge only a committed predecessor, not an unrelated incoming change. Wall clocks and maximum positions do not pick winners. An operator resume reset advances the shared epoch and removes old queued checkpoints; local UI history deletion is per-record removal, not a claim of global forensic erasure or a new server reset API. Old encrypted service logs/backups can remain. A server restore changes generation and pauses uploads without losing local work. Automatic restore reconciliation/retention/compaction and public/multi-user enrollment are not complete.

The service's bounds (since platform #224): 20,000 queued changes on the device, 50,000 server records including tombstones, 100,000 log entries, 20,000 receipts, 100 changes/page and 16 enrolled devices per owner. Signed-in requests are rate limited per device (6,000 a minute); a 429 shows "Sending a large library" and automatic sync retries after a minute. A large initial library can fail visibly at a bound; it is never silently truncated. Cleartext is admitted only for literal `127.0.0.1` local development; the Android network-security exception is scoped to that loopback address. The default remote policy remains verified HTTPS, with redirects refused. The server still binds loopback; no hosted deployment is included.

## Validation

Use pinned JDK 25 / Gradle 9.5.1 / Android SDK 37 from the foundation guide:

```text
gradle :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest
```

Actual cross-client validation is orchestrated by desktop `tools/fork/validate-media-sync.cjs` against the packaged FreeTube executable and the matching Test APKs on the explicitly selected `DD_Player_Foundation_API36` emulator. The default helper rejects physical hardware and all other AVD names. A separately authorized fresh-phone path is described below. Install only on that dedicated emulator; never invoke an unqualified connected-device task while a personal phone is attached. The Test identity remains `com.drivedeck.player.test`; extractor source pin remains `c68e10e2e97495877832d8df6cbac55478083019`.

`MediaSyncIntegrationTest` uses the actual default app DB and Android Keystore, verifies the ordinary HistoryRecordManager read, checks protected Node→Android enrollment/record interoperability and changed-key rejection, migrates a reconstructed 901 schema without losing the existing library, and exercises real settings in portrait/landscape. Named phases cover bidirectional exchange, removal/rewind, offline edits, process-stop retry and explicit concurrent-resume resolution. Synthetic credentials are staged in the Test app's private cache. The helper resets only task-owned sync state and its own synthetic rows; never run it against a personal app profile. That original emulator slice performed no installer, personal-device installation, release or hosting; the explicitly authorized phone follow-up is recorded below. Build success is not an A/V or audible-output claim.


## Physical-phone follow-up

Approved PR #18 is integrated at e74c24db4bc469065424ec7d2df73375f04fe60c;
desktop #5 and platform #29 are also merged. The fresh ARM64 Test install
passes the physical-phone subscription/resume sequence and native settings
import, Sync now and disconnect controls. MediaSyncPhoneValidationTest is
separately guarded by a private random permit and an empty-library preflight;
MediaSyncIntegrationTest remains emulator-only. Process-local UI inspection
avoids the shared phone-wide automation service. See
[PHONE_VALIDATION.md](PHONE_VALIDATION.md) and
[phone-evidence.json](phone-evidence.json) for exact evidence and limitations.
The real DocumentsUI choice is intercepted, full provider gestures/playback and
existing-library upgrade remain unproved, and no service is deployed.

## Older Android / display tablet validation

The Fire display's API30 audit found a direct API33-only readNBytes call in the
protected importer. The bounded MediaSyncEnrollmentInput helper replaces that
call without changing the 16 KiB limit or product minimum API. Four focused
input regressions plus the two existing unit tests pass; the rebuilt importer
calls the helper in Dex. Physical-tablet validation passed in the exclusive Fire-only window coordinated
with the Spotify chat: eleven invocations/six methods, real stores/Keystore,
native enrollment, two-way sync, recovery, both orientations and safe disconnect.
DD Home was restored; see [TABLET_VALIDATION.md](TABLET_VALIDATION.md) and
[tablet-evidence.json](tablet-evidence.json) for exact scope and the preserved
display/phone ownership boundary.
## Expanded library follow-up

Playlists, Watch Later and latest per-video watch history are an explicit opt-in follow-up; see [library v2 contract](LIBRARY_V2.md). Existing subscription/resume enrollment does not silently enable the new data.


## Real-app convergence campaign, 2026-10-28

The [repeatable local campaign](REAL_APP_E2E.md) records actual Electron/Android/service
checks for subscriptions/categories, offline/restart/conflict recovery and
history/resume. All14 scenario rows passed; owned guest/privateADB/test service
are stopped, independently reconciled READY at24/30 instrumentation attempts.
These are test branches awaiting review, separate from import candidates.
Sync is manual; no general settings propagation is implemented. Nonempty
playlist/Watch Later item roundtrips and NAS/personal-library field gates remain.

## Automatic sync

`MediaSyncAuto` (with `MediaSyncWorker`) runs the same `MediaSyncClient.sync()` as Sync now through WorkManager: a periodic job about every 15 minutes with a network connection, one job 10 seconds after app start, one job 2 seconds after the app comes to the front (when the last sync is over 30 seconds old, #54), and one job 30 seconds after the last local change to the synced Room tables (the delay restarts on each change). Unreachable service results in WorkManager back-off. A conflict (other than a resume position), a restored service or an upgrade-required error stops it until the user acts in settings.

DriveDeck can list unfinished videos with their saved position through the library page `lib:continue` (advertised as `com.drivedeck.youtube.continue=v1`, only while Share library with DriveDeck is on). It uses PipePipe's own finished rule, includes positions synced from other devices, and orders by the latest watch. Each item's subtitle reads "Channel · 12:34 left" and its extras carry `com.drivedeck.youtube.progress_ms` and `duration_ms`. Empty library pages now return a `status:empty` item instead of an error status. Settings shows one **Pause automatic sync** / **Resume automatic sync** entry and the last sync time. The setting is stored per enrollment in the existing `dd_media_sync` state (no Room schema change) and defaults to on. A process-wide lock serialises settings and background syncs. Nothing is scheduled without an enrollment, and sync never starts playback.

## Titles for synced items

Synced videos arrive as bare IDs and are stored as `Synced video: <id>` (or `Synced resume: <id>`). `MediaSyncHydrator` fills in up to 20 such titles (and the channel name when empty) per pass from YouTube's public oEmbed endpoint, after each completed sync (background or Sync now). Only rows that still hold their placeholder title change. Nothing is added to the sync protocol or sent to the sync service. Failures are ignored and retried on a later pass. Channel names and pictures for synced subscriptions are filled in by the normal feed refresh.

## Real-size libraries and personal lists (platform #224)

- **History window.** Only the newest 2,000 watched videos are offered as `history` records, and only the newest 2,000 saved positions as `resume` records. A record that was already shared stays shared when newer watches push it out of the window; nothing is removed for age. A saved position of 0 is no position: it is not offered, and rewinding a shared one to 0 removes it on the other devices.
- **No per-kind 5,000 caps.** Subscriptions, playlists and history are no longer refused at 5,000 rows; the service's record limit applies and is shown as "item limit" in settings.
- **Faster saves.** Outbox entries keep their record key, record keys are computed once per identity, and acknowledgements are saved every 50 changes or every 5 seconds (every change is sealed and saved before it is sent, so a retry sends the same bytes and the service answers from its receipt).
- **State in parts.** Android reads a database row through a 2 MB window, so a large sync state is saved in parts: `dd_media_sync` row 1 keeps the small settings and the part count, rows from 1000 hold the text. No schema change; Disconnect clears the parts too.
- **Personal lists (version 4).** YouTube search history (Room `search_history`, newest 200 offered), hidden channels by ID (`filter_by_channel_id_key_set`, stored as `YouTube:UC…`), hidden channels by name (`filter_by_channel_key_set`) and blocked title words (`filter_by_keyword_key_set`). Received searches are not stored while "Remember search history" is off. List conflicts resolve without the user: the device that changed the entry last wins, except that a search keeps its newest time. Other settings are not synced.
- **Account.** Each sync asks `GET /v1/account` (at most every six hours once known). Settings shows "Signed in as …" and the device name. A service that answers also supports lists, so they switch on with playlists and history; an older service answers 404 and lists wait for the update. Lists add an upgrade barrier: once one is shared, older apps get "update needed", so update DD PipePipe and DD FreeTube together.
- **Evidence.** `LargeLibrarySyncTest` (instrumented, dedicated emulator, local platform service) builds 6,000 watched videos, 600 saved positions, 400 subscriptions and 250 searches and syncs them to a second device. Run it with two enrollments pushed to `/data/local/tmp/dd-large` and `-e enrollments /data/local/tmp/dd-large`; set `disable_android_auto_key` first on a slow emulator. On 2026-12-01 a cloud emulator without hardware acceleration (about 100 times slower than a phone) was too slow to finish it in an hour. It did save a 3.6 MB sync state as 19 parts of at most 200,000 characters, which a single row could not hold, and the upload was still progressing without errors when it was stopped (407 records). A run on a real device or an accelerated emulator is still open.
