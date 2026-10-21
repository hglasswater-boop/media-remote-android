# RQ queue handoff: 0.6.18 device-validation build

## Confirmed failure boundary

On Sony802SO / Android 10 with YouTube Music **9.34.52**, a Lounge `setPlaylist`
selected the expected song but `playFromUri` produced a song-based mix, not the
sender's queue. Changing HTTPS to `vnd.youtube.music` did not repair it.

A read-only `navigation/resolve_url` comparison using the matching Android Music
client version returned only a video watch endpoint for RQ URLs (with and without
index/ctt/params). An ordinary PL playlist control retained `playlistId`. The
installed client's URI callback uses this resolver. The anonymous backend probe
is not identical to the device's authenticated context, but agrees with its UI.

## Narrow correction

For RQ selections only, use `playFromMediaId` with an embedded WatchEndpoint:

| Message | Wire fields |
| --- | --- |
| MediaItemInfo | 1: video/server ID; 3: Command |
| Command | 48687757: WatchEndpoint |
| WatchEndpoint | 1: video ID; 2: playlist ID; 3: internal index (not used for RQ playback) |

Serialize protobuf then URL-safe base64 without padding/wrapping. Fields 1/2
were verified against the installed client's generated schema and parsing code.
Although field3 exists, it must be omitted for RQ playback: a controlled device
comparison for the same incoming Far Caspian `Questions` video/RQ showed that
including Lounge index22 selected the wrong item, while omitting it selected
Questions / Far Caspian. Do not convert, decrement or otherwise forward the
Lounge position into this private endpoint format.

A temporary ADB-shell MediaSession diagnostic (no production app changes) sent
the selected video and the received RQ through this encoding. The local queue
then matched all 15 consecutive titles available in the TV `/next` sample,
including later original-playlist songs. This is stronger evidence than the
displayed playlist title alone. A subsequent dispatch with index 25 retained the
selected song/queue; this does not independently prove arbitrary-index behavior.

The sampled RQ already contained extra mix tracks inserted by earlier faulty
playback. Transferring that queue cannot undo its previous mutation or prove that
the original PL playlist ID/name has been recovered. No RQ-to-PL substitution is
performed, and no local synthetic queue is installed.

## Compatibility and unresolved limitations

- Internal format: tested on YTM versions **9.34.52**, **9.35.54**,
  **9.36.50**, **9.38.51**, and **9.39.53**. The receiver attempts RQ handoff when a YouTube
  Music MediaSession advertises `ACTION_PLAY_FROM_MEDIA_ID`, regardless of its
  version number. This avoids rejecting a compatible app update solely because
  its version has not been added to a list. An advertised action and successful
  Binder dispatch do not prove playback; the receiver still waits for the
  MediaSession track transition before confirming the sender selection.
  Ordinary PL/song URI behavior remains unchanged.
- `ctt` and `params` remain stored in Lounge state but are **not forwarded** by
  this adapter. Their native field mappings are unverified. The successful probe
  used the existing device account. Cross-account/private-queue access and these
  parameters' additional semantics remain unverified.
- Never silently fall back to the URI route for an RQ: that route is known to
  discard the queue. A dispatch exception/unavailable transport returns false.
- Logs distinguish dispatch from acceptance, include IDs/index and presence flags
  only, and do not include encoded media IDs or opaque credential values.
- If a future YouTube Music version changes its private MediaItemInfo parser, the
  RQ handoff may still fail. The receiver must not report an unconfirmed selection
  as successful or silently switch to the URI route, which loses the queue.
- Playback acceptance, following tracks, sender display, reconnection, and the
  sender's playlist title still require end-to-end testing after installation.

On 2026-09-25, the installed 9.38.51 receiver received a sender `setPlaylist`
for `Unwind`, but the version gate rejected it despite an active controller
advertising `ACTION_PLAY_FROM_MEDIA_ID`. A one-shot shell MediaSession probe using
the same requested video and RQ list changed local playback to `Unwind` and built
a 25-item queue. This verifies that 9.38.51 accepts the encoded WatchEndpoint
used by the adapter. A same-song probe beforehand also restarted playback and
rebuilt the queue. After installing signed test build 0.6.34 b1080, the sender
selected `Unwind` again. The receiver dispatched `playFromMediaId`, confirmed
the MediaSession transition to `Unwind` / Paco Versailles, and sent its requested
video ID and RQ queue through Lounge with HTTP 200. The user confirmed that the
sender also displayed `Unwind`.

On 2026-10-05, signed test build 0.6.35 b1081 was installed over 0.6.34 on the
same Sony 802SO, now running YouTube Music 9.39.53. The sender selected `Forever`
(video ID `JG7HJ7EWpdk`) in an RQ queue. The receiver dispatched
`playFromMediaId`, confirmed a MediaSession transition to `Forever` / Pale,
and sent the same video ID and RQ list through Lounge with HTTP 200. The user
confirmed that the sender also displayed `Forever`.
- For a fresh `setPlaylist`, the receiver now waits for the requested track to be
  confirmed in MediaSession before applying `currentTime`, including zero. This
  prevents the previous track's final position from being clamped to the new
  track's duration and shown as an immediate seek to the end.
- Empty-identity transition publications and ambiguous local catalog identities
  are separate issues; this change does not claim to fix them.

## Follow-up: native RQ index omission (0.6.22)

`playFromMediaId` uses the requested video ID as the RQ anchor. Retain the Lounge
index for outgoing `nowPlaying`/queue context, but omit it from the native
MediaItemInfo. A same-device controlled dispatch with `videoId=mO5kvldneUM`
and the active RQ confirmed Questions / Far Caspian only without field3. This
is a version-scoped interoperability observation, not a claim about the public
meaning of field3.

## Follow-up: local Next handling (0.6.19)

The player exposes a 25-item **sliding queue window**, not the full Lounge queue.
After `Next`, its active item and window index are both zero, while the first two
or more queue IDs are the previous window shifted left. Use that two-consecutive-ID
proof to advance the stored absolute Lounge index and select the corresponding
received video ID. Do not use title-only matching or catalog search in that case.

This is deliberately limited to a verified forward overlap (at most five items).
Random selections, rewrites, short/unrelated windows and invalid queue IDs still
fall through to the existing media-ID/catalog logic. The RQ display-name limitation
is unchanged: Lounge supplies an RQ queue ID, not the sender's original PL title.

## Follow-up: duplicate selection messages (0.6.20)

Lounge can emit two identical `setPlaylist` messages a fraction of a second apart.
The second can arrive after the MediaSession has begun changing, so replacing the
selection baseline then makes a real transition look unchanged. While the same
target is within the four-second pending-selection guard, retain the first
baseline and command; update the received context but do not dispatch or seek
again. A later intentional same-song selection is not suppressed after the guard.

## Follow-up: same-title queue replacement (0.6.21)

`Questions` demonstrated that a sender can select a different video/queue while
the receiver is already displaying the same title and artist. A title transition
alone cannot confirm it. The MediaSession queue item IDs changed for the first
two visible entries when YTM installed the requested queue; treat that as a
transition for the pending sender target. This lets the received target ID win
over a stale title-based catalog cache. It is not a title-only heuristic.

## Validation procedure

### Questions identity regression (0.6.28)

On 2026-09-06 / YTM 9.35.54, the sender requested `mO5kvldneUM` at index 22.
The receiver confirmed that selection on the transition to Questions, then immediately
deferred nowPlaying with an empty mediaId. Catalog fallback published `7NR7khHSGfM`
without playlist context, and the sender returned a 48-item queue instead of 47.

The publication path reconciled the same snapshot twice, before committing the new
baseline. The second pass invalidated the identity confirmed by the first pass.
Reconcile once before publication; route getNowPlaying through that same synchronized
path, and serialize selection updates and identity reconciliation with publication.

Device regression check: select the white-cover Questions from a fresh sender queue;
verify the first and subsequent nowPlaying keep `mO5kvldneUM`, the received list/index,
and a position near zero. Verify the sender artwork and absence of an inserted Questions
separately. Existing queues may already contain an item inserted by older builds.

`diagnostics/QuestionsIdentityRegression.java` exercises the actual APK's reconciliation
and publication methods with the captured empty-mediaId transition. It uses in-memory
preferences and an inactive session, so it does not touch playback, app data, or the network.
Compile with javac against android.jar, dex the resulting classes with d8, and push the
dex plus the APK to `/data/local/tmp`. Run with
`CLASSPATH=/data/local/tmp/questions-regression.dex:/data/local/tmp/questions-after.apk app_process /system/bin QuestionsIdentityRegression`.
On Sony 802SO, 0.6.27 b1062 fails with "Publication discarded the selected Questions
identity"; the 0.6.28 debug APK passes. This checks publication, not sender UI rendering.

### Same-track restart (0.6.29)

The 0.6.28 device retest exposed a second path: selecting Questions while Questions
was already playing reset playback from about 16 seconds to zero without changing
the title or queue IDs. The four-second guard expired and catalog search again
published `cDSzXrgc7YU`. Include the player's monotonic position-update timestamp
in snapshots and recognize a fresh playing/paused update near the requested position.
An unchanged timestamp, normal progress, or a buffering snapshot cannot acknowledge
this restart. The diagnostic also exercises this same-track case with a stale cached
mediaId; unit tests cover stale timestamps, buffering, progress, and nonzero positions.

### Same-RQ playlist replacement (0.6.30)

The user selected Attempt (`qnqBSZ_m6-4`) from メロウ, while the sender header remained
Favorite Songs. The captured setPlaylist replaced the contents with 57 videos but reused
the same RQ ID. Its videoEntry contained serializedMdxMetadata and no sourceContainerPlaylistId.
Both anonymous and credentialed TV /next returned the generic title キュー; the credentialed
response's expanded video list exactly matched all 57 received IDs. Do not substitute a
guessed original PL ID or hard-code the display name.

Inspection of YTM 9.35.54's playlistModified handler found a concrete missing field:
when videoId is nonempty and firstVideoId is empty, the handler skips its playlist-change
event. Supply firstVideoId separately from the current videoId, and proactively send the
notification after a new selection or changed queue has been confirmed. Do not notify on
each progress tick or on an unchanged sparse update. Preserve repeated video IDs so the
sender's absolute indexes remain valid. The header refresh remains a device-validation
candidate until the sender screen is checked after installing this build.

### Source-context diagnosis (0.6.31)

The user's 0.6.30 retest still showed Favorite Songs for Attempt from メロウ.
Do not treat the firstVideoId change as a fix for the header. In the inspected
9.35.54 client, remote queue synchronization fetches the items, and its completion
skips playback navigation when the RQ ID equals the current playlist ID.

The earlier trace omitted playerParams and serializedMdxMetadata, which the stock
TV receiver carries into its WatchEndpoint source context. Therefore the earlier
/next probes did not reproduce the complete request and cannot rule out a title
in that context. 0.6.31 changes diagnostics only, not playback behavior. During
bounded USB diagnosis, enabling both LoungePlaylistTrace and LoungeSourceTrace
at DEBUG records the selected entry's opaque metadata, playerParams, and listCtt
for an authorized read-only YouTube query. Both are off by default. Do not log
opaque context for all queue entries, publish the trace, or send it elsewhere.
Reset both tags to INFO when capture ends. A new selection is needed because the
missing fields cannot be recovered from the previous allowlisted trace.

The 2026-09-06 19:42 retest captured Attempt at index 0 with 57 video IDs and
the same RQ ID. The selected entry's serializedMdxMetadata decoded to four bytes:
protobuf varints field 1 = 1 and field 2 = 21. playerParams contained flags and the
RQ ID, with no explicit source-container ID or playlist title. Supplying the
captured source context to a read-only TV /next query still returned キュー and
an expanded list matching all 57 received IDs. A WEB_REMIX /next comparison
returned no queue header. These queries do not establish how the sender updates
its header; do not invent a PL ID or treat the opaque metadata as a title.
The detailed trace was disabled after capture. Playback settled on Attempt with
the requested video ID; the playlist-name problem remains unresolved. Confirm
the sender's actual YTM version before relying on the receiver APK's UI paths.

The user subsequently confirmed the sender is also YTM 9.35.54. A read-only
music/get_queue lookup returned item renderers and queueContextParams, without
a queue header; item navigation endpoints retained the RQ ID. At lookup time the
user had already selected a different 100-item queue (logged at 19:46:33), so do
not compare that response's items with the earlier 57-item Attempt trace. Static
client inspection alone has not established a receiver-side header fix. Further
diagnosis needs the sender's actual runtime state, rather than another unverified
payload change. No playback change was released after the diagnostic build.

### Premature selection acknowledgement (0.6.32)

With the sender SCG19 connected over USB on 2026-09-07, its six DEX files were
byte-identical to the receiver's 9.35.54 APK. Selecting La lune from Favorite
Songs caused the receiver to acknowledge its video ID while its snapshot still
said Some Feeling. The same sequence appeared in the earlier Attempt/Fade Out
trace. A fresh position reset alone was being treated as a same-video restart.

Remember whether the requested video was already confirmed before dispatch, with
a baseline matching the last confirmed track. Only that case may acknowledge a
clock reset without a track/queue transition. Keep this flag across duplicate
setPlaylist messages. The APK regression now rejects an old-title clock reset
before accepting the actual new-title transition; it also retains the confirmed
same-Questions restart case. The 0.6.31 APK fails the added regression. This fixes
premature acknowledgement; sender playlist-header behavior requires separate
device verification and must not be called fixed based on this regression.

### Fixed-window local navigation (0.6.33)

On 2026-09-07, the receiver MediaSession had moved from `Voodoo?` to `On Your Mind`,
but the sender remained on `Voodoo?` and extrapolated its displayed time past the duration.
The receiver exposed 25 stable queue rows and advanced only `activeQueueItemId` / queueIndex;
the existing adapter handled a sliding window but not this fixed-window form. Catalog search
could not resolve `On Your Mind` (repeated score 135 rejections), so the new identity was never
published.

When at least two positive queue IDs remain at the same positions, map the proven active-index
movement onto the last confirmed absolute Lounge index. Reject unchanged, out-of-range, large,
or rebuilt-window moves. If neither this nor another identity path can resolve a detected new
track, send one buffering state for the last confirmed item so the sender stops extrapolating
its old playback clock while resolution is pending.

Build/test/lint. Update with the same signing certificate (do not clear app data).
Capture the documented diagnostic tags. Reconnect the sender and select a new
song from Favorite Songs, recording title/artist. Correlate incoming IDs/index,
`RQ playFromMediaId dispatched`, detected metadata/queue and outbound nowPlaying
HTTP result. Compare subsequent queue titles with the incoming/server queue;
verify the sender screen separately. HTTP 200 alone is not UI verification.

Credential-bearing trace files and decompiled third-party client files stay
outside the repository. Unit tests cover only the original adapter's wire format
and validation, not an emulation of YouTube's service.

### Repeated DIAL status polling (0.6.36)

On 2026-10-08, the receiver log showed `GET /apps/YouTube` every 4–6 seconds
while the song was unchanged. Each request started three forced full state
updates, sending the same `playlistModified` and `nowPlaying` roughly every
0.75–1.5 seconds. The sender's seek bar jittered and its playing-on-device
message flashed during this traffic.

DIAL status requests are also routine polling. The receiver now starts the
full retry burst only on the first request from a sender address or after at
least 30 seconds without a DIAL app-status request from that address. Normal
MediaSession position and track updates still flow through the periodic Lounge
sync; a sender wake after quiet polling still
gets the full playlist refresh. Verify on the connected sender after installing
the signed test build; a receiver log alone cannot confirm the visual fix.

### Sender command without loungeStatus (0.6.38)

On 2026-10-08, the receiver advanced to `Hématome` while the sender remained on
`Original Girl` and showed a position beyond the previous song's duration. The
receiver had accepted a `setPlaylist`, but routine DIAL polls no longer forced
full state bursts and no periodic MediaSession update reached the sender. A
sender may send Lounge commands without a fresh `loungeStatus` after the receiver
binds.

After processing any such command, the receiver now marks the sender active and
starts periodic MediaSession sync. This keeps automatic track changes flowing
without restoring playlist notifications on every DIAL poll. Check both device
screens and the receiver log after a natural track transition; the code change
alone is not end-to-end proof.
The 0.6.37 test build incorrectly treated the bind `noop` keepalive as a sender
command; the final guard allows only known sender control and state requests.

### RQ autoplay divergence and repeated nowPlaying (0.6.39)

On 2026-10-08, selecting `Original Girl` through the sender reached the receiver.
At the natural next transition, the sender showed `Driveway` (video ID
`yJI7U5gYjek`) while the receiver played `Paradigm`. The receiver had treated a
MediaSession queue index move as proof that its next song was the sender's next
video ID. YouTube Music had built a different local autoplay queue for the RQ
list. The receiver also sent `nowPlaying` every second because it compared the
raw empty MediaSession ID with its previously confirmed ID.

The receiver now requests the sender's next RQ video ID when its local queue
advances and waits for a real MediaSession transition before acknowledging it.
The periodic comparison uses the confirmed snapshot identity, so an unchanged
track no longer causes repeated `nowPlaying`. This needs a signed-build device
check: select an RQ song, advance naturally, then compare both screens and logs.

### Receive acknowledgement and position-update race (0.6.40)

After several hours on 0.6.39, the receiver played `インコンプリート` / 流線形
while the controller retained `日本ロマンチック街道` / sucola and its connected
display. Two independent code paths could lose synchronization:

- `sendMessageQuery(null)` incremented BrowserChannel AID for every outgoing
  status message. AID acknowledges the last array received from the server;
  advancing it for outgoing messages can skip unread sender commands after a
  backchannel reconnect. AID now changes only when an incoming array is parsed,
  and a new bind starts at -1. Tests send 18,000 playback updates before the next
  incoming command and verify that the receive cursor stays unchanged.
- The position-state drain reconciled track identity before the periodic track
  publisher. At an automatic transition, this could map a different local track
  to the sender's next queue ID before the RQ correction ran. Position updates
  now wait for the track publisher to confirm the current snapshot.

Reference: [Google BrowserChannel implementation](https://github.com/google/closure-library/blob/master/closure/goog/net/browserchannel.js)
uses the last received array ID for both forward and backchannel AID parameters.
These code checks require a signed-build device retest, including a reconnect
and subsequent sender commands; a short matching title alone is insufficient.

During the live failure, pressing Pause and Play on the controller resumed
periodic sync and the receiver published `月の椀` / サカナクション. This shows
that the receiver had stopped observing playback while the sender retained its
Cast UI. A `loungeStatus` without a remote sender previously stopped updates and
discarded playlist context. Once started, observation now continues while the
controller is in the background, and reconnecting the same screen preserves
playback context. The full track publisher handles sender reconnects as well as
periodic changes; the position-only drain waits for its confirmed snapshot.

Pending selections also no longer accept the sender queue's positional mapping
as proof of playback. The old native queue can expose the same size and index
before metadata changes; confirmation requires the direct requested video ID
or an accepted MediaSession transition.

### Exact requested-video verification (0.6.41)

The 2026-10-21 two-device trace showed the native player already playing Centro
(`VxHTOxrKDUQ`) at the next queue position. Its raw MediaSession video ID was
empty. The receiver incorrectly treated that as divergence, redispatched the
same song, then waited for another transition; the controller remained on the
previous song in buffering state. Search could not recover the ID because it
only found a live rendition (score 135, below the unchanged threshold of 150).

The receiver now fetches the requested video directly through anonymous
WEB_REMIX `/next` metadata, accepting only its exact video ID row and matching
title, artist and duration (within 2.5 seconds). Lookups run on the identity
worker, with a bounded cache and short negative cache. If the correct next item
is already playing it is confirmed without redispatch. Unknown metadata leaves
the previous confirmed identity intact and does not cause guessed playback.
Only verified title/artist conflict triggers correction. A stale or unavailable
duration alone cannot trigger a restart. This can delay synchronization when the
catalog is unavailable or localized metadata differs; it does not guarantee
gapless audio or eliminate all divergent native autoplay.

The b1090 trace also showed an intermediate return to Fall Harder being
incorrectly confirmed as Jamaica's ID. A mere MediaSession transition is no
longer accepted as selection proof. Exact-ID metadata can establish identity
when the native ID is absent, and the live track/request are rechecked before
applying asynchronous results. The identity-only preference namespace is
versioned to discard associations written by the old transition-only rule;
pairing and other app settings are retained. The b1090 callback change is
reverted; the existing periodic sync remains in use.

Regression checks cover already-playing Centro, previous-song metadata,
different artist/live recording/duration, missing metadata, and exact-ID JSON
row selection. End-to-end audio and both-screen acceptance require a signed
0.6.41 device test; offline tests do not establish these results.
