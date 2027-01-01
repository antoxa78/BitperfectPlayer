# Changelog

## 3.3.0-beta2 - 2027-01-01

### Added

- **Signal honesty badge on Now Playing.** The track header now shows **BIT-PERFECT** only when the active path is verified (USB driver holding the DAC or Android accepting the bit-perfect mixer preference), **RESAMPLED** when playback is confirmed to use the standard mixer, and hides the badge while inactive, reconnecting, verifying Strict USB or unknown.
- **Now Playing home card artwork and progress.** The home-screen Now Playing card shows embedded cover art when available and a bottom progress bar driven by a throttled ticker that backs off while the card is off-screen.
- **Higher-contrast home cards and stronger focus.** Brighter card surfaces/subtitles and a double-layer focus ring with accent halo improve readability and focused-card visibility from TV distance.

### Build

- `versionCode` 90, `versionName` `3.3.0-beta2`.
- Signed release APK: `Bitperfect-Player3.3.0-beta2.release.apk`.
- 142 unit tests pass (130 app, 7 USB driver, 5 USB wrapper).

## 3.3.0-beta1 - 2027-01-01

### Added

- **Signal Path panel.** Long-press the DAC button on Now Playing to inspect the selected source format, decoder output, Android AudioTrack/mixer status or active USB stream, USB slot width versus advertised DAC resolution, clock readback and fixed/muted volume state. DAC details remain available from the same dialog.
- **Strict USB output mode.** Opt-in fourth audio output mode that requires verified USB delivery: sample-rate readback, matching channel count and integer PCM/DoP within the DAC's advertised resolution. Float decoder output is accepted only when every sample maps exactly to the integer grid. Verification failures, format changes and disconnects stop playback instead of falling back to Android audio.
- **Improved network recovery.** HTTP/HTTPS/SMB retries use bounded backoff (2, 4, 8, 16 and 30 seconds), restore the retry budget after 30 seconds of stable playback, restart live streams at their default position, refresh SMB handles after premature EOF, and skip permanent failures (authentication, missing files, TLS and permanent HTTP 4xx responses). Pause and Stop cancel pending recovery.
- **Regression coverage** for audio-mode migration/DAC switching, pending reconnect cancellation, DLNA station switching and USB teardown ordering, strict USB output, DLNA volume/mute, queue selection/restoration and native USB PCM/DoP silence.

### Changed

- **DLNA USB station switching and deferred play** now share the central deferred-playback scheduler. Replacing a live station releases the old USB output before loading the new stream and preserves the remaining teardown grace period across rapid URI changes and Stop → SetURI → Play sequences.
- **DLNA volume** reports fixed USB level honestly: 0 (mute) and 100 are accepted, intermediate levels return the fixed-volume fault, and Android fallback retains digital volume control.
- **USB format parsing** uses the claimed playback interface, selects the endpoint from the chosen alternate setting, and distinguishes container width from valid advertised resolution.
- **USB mute** is applied at native URB packet submission for both PCM and DoP, so zero volume is true silence while nonzero bit-perfect audio remains unscaled.
- **Playlist dialog** binds from an immutable snapshot, refreshes on timeline changes and rejects stale clicks after remote queue replacement/clear.
- **Source namespace** is `com.antoxa78.bitperfectplayer`; the existing `applicationId` is unchanged for in-place upgrades. A manifest activity alias keeps the original `com.example.bitperfectplayer.UsbAttachActivity` identity so the Android "Remember DAC Permission" setting survives the rename.
- **Maintainability refactor:** DLNA transport moved to `DlnaTransportController`; USB detection, routing diagnostics and permission gating moved to `UsbAudioSupport`/`UsbPermissionGate`; playback recovery moved to `PlaybackRecoveryEngine`; queue persistence moved out of the service; launcher settings, file browsing and library scanning moved to `MainSettings`, `FileBrowser` and `LibraryScanner`; `AppSettings` is now used as the typed preference layer.
- **Startup performance:** persisted queue decoding and recent/share/folder JSON parsing run off the main thread; large launcher data populates adapters asynchronously.

### Performance

- **Queue persistence** serializes the full playlist only when the timeline/playlist changes. Track transitions update only selection metadata and index/position, and the periodic position saver updates only index/position.
- **MPD library** compiles filter predicates/regexes once per query, skips rebuilding queue IDs while the timeline is unchanged, and reuses cached metadata for unchanged files on rescans.
- **File scans/sorts** classify extensions once, avoid repeated lower-casing and remote `isDirectory()` calls, use allocation-free natural-number comparison, and recycle intermediate album-art scaling bitmaps.
- **Main-thread churn** reduced by coalescing wake-lock updates, hoisting DLNA regex parsing, sharing title delimiters and avoiding per-tick `String.format` time construction.

### Fixed

- **DLNA AVTransport controls returned UPnP 501 on 3.3.0-beta1.** The service-to-DLNA host callback for active USB output resolved to itself and overflowed the stack during `SetAVTransportURI`. It now explicitly calls the service implementation; SetAVTransportURI, SetNextAVTransportURI, Play, Pause, Stop and Seek verified on the Shield.

### Build

- `versionCode` 89, `versionName` `3.3.0-beta1`.
- Signed release APK: `Bitperfect-Player3.3.0-beta1.release.apk`.
- 141 unit tests pass (129 app, 7 USB driver, 5 USB wrapper).

## 3.2.0-beta19 - 2026-12-30

### Fixed

- **DLNA radio station changes could leave the USB DAC silent.** Replacing the current URI through `SetAVTransportURI` now stops the old playback stream and releases its direct USB `AudioTrack` before loading the new station. An incoming `Play` request waits for the 600 ms USB HAL teardown grace period, then prepares and starts the new stream. Gapless `SetNextAVTransportURI` transitions are unchanged.

### Build

- `versionCode` 88, `versionName` `3.2.0-beta19`.
- Signed release APK: `Bitperfect-Player3.2.0-beta19.release.apk`.
- 93 unit tests pass.

## 3.2.0-beta18 - 2026-12-25

### Added

- **Playback source indicators for network shares and external drives.** The Now Playing info rows/chips, home-screen Now Playing card, and screensaver now show **Playing from network share** or **Playing from external drive**, matching the existing DLNA indicator. Classification covers SMB/CIFS URIs, removable volumes under `/storage`/`/mnt` (and `/media`), and SAF external-storage documents while leaving internal storage and HTTP streams unmarked.
- **Audio output path in the audio properties row.** The active output label (for example **USB Audio Driver** or **Bit-perfect Android**) moved from the track header into the accent-tinted properties pills beside codec, bitrate, sample rate and bit depth. Fallback paths such as `Android Audio · no USB DAC` are shown as separate pills, and the row refreshes live when the USB driver claims or releases the DAC.

### Fixed

- **`.ape` playback over DLNA failed with a playback error.** DLNA casts deliver files as `http://` URLs, but the APE/WavPack extractors only accepted `file://`, `smb://` and `content://` sources, so playback fell through to Media3's default extractors (`UnrecognizedInputFormatException`). Added `HttpSacdRandomAccess` with byte-range GET requests, read-ahead caching, redirects and Content-Length probing; APE, WavPack and `.apl` link files now work over HTTP(S).

### Build

- `versionCode` 87, `versionName` `3.2.0-beta18`.
- Signed release APK: `Bitperfect-Player3.2.0-beta18.release.apk`.
- 93 unit tests pass.

## 3.2.0-beta17 - 2026-12-25

### Added

- **DLNA stream indicator.** Playback loaded by the embedded DLNA renderer is now marked in the MediaItem metadata and displayed as **Playing via DLNA** in the Now Playing info row, as `DLNA stream · Artist` on the home-screen Now Playing card, and as a row in the screensaver. The marker is stored only in memory on the media item (not in the resumed queue), so restored local playback does not show the DLNA label.

### Build

- `versionCode` 86, `versionName` `3.2.0-beta17`.
- Signed release APK: `Bitperfect-Player3.2.0-beta17.release.apk`.
- 86 unit tests pass.

## 3.2.0-beta16 - 2026-12-23

### Fixed

- **`.m3u8` playlists could not be loaded from ymuse.** ymuse strips only `.m3u` from a library playlist filename before sending `load`, so selecting a `.m3u8` file sent `load "Name.m3u8"`. The embedded MPD server indexed playlists only by their extension-less name and answered `ACK 50 No such playlist`. Stored-playlist lookup now accepts both the listed base name and the actual filename with extension (`.m3u8`, `.m3u`, `.pls`, `.cue`), case-insensitively and with an optional directory prefix.

### Build

- `versionCode` 85, `versionName` `3.2.0-beta16`.
- Signed release APK: `Bitperfect-Player3.2.0-beta16.release.apk`.
- Regression tests for MPD playlist-name resolution; 86 unit tests pass.

## 3.2.0-beta15 - 2026-12-23

### Added

- **DLNA renderer gapless next-track playback.** `SetNextAVTransportURI` with a different URI now queues the next track as a second MediaItem, letting ExoPlayer preload it and transition gaplessly instead of treating the call as a same-stream metadata update. An empty `NextURI` clears the queued track; same-URI metadata updates (pa-dlna live streams) keep working. `GetMediaInfo` and GENA `LastChange` now report the real `NextURI`, metadata and track count while a track is queued. Unit tests cover queueing, clearing, promotion and the reported properties.

### Fixed

- **Volume blast after switching from direct USB playback to the Android audio path.** Direct-to-delegate sink switches (fallback, format change and tunneling) did not carry the saved volume to the delegate, so a muted or low-volume direct track could fall back to the Android path at full volume. The stored volume is now applied on every delegate switch, and `UsbAudioSink` forwards volume changes during Android-path fallback instead of dropping them. Volume 100% remains bit-perfect.

### Build

- `versionCode` 84, `versionName` `3.2.0-beta15`.
- Signed release APK: `Bitperfect-Player3.2.0-beta15.release.apk`.
- Root `./gradlew testDebugUnitTest` now builds: the `probe` helper module compiles against SDK 37.1 to match `androidx.core:core:1.20.0`.

## 3.2.0-beta14 - 2026-12-22

### Added

- **DLNA Renderer (UPnP MediaRenderer).** The player can now be used as a cast target from phones, tablets and PCs on the local network (BubbleUPnP, VLC, mconnect, Windows "Cast to Device", fooyin bridges and pa-dlna). It advertises itself over SSDP on `239.255.255.250:1900` with a `WifiManager.MulticastLock` so discovery works over Wi-Fi, serves the device description and SCPDs over HTTP (default port `49494`), and implements AVTransport:1 (SetAVTransportURI, SetNextAVTransportURI, Play, Pause, Stop, Seek, transport info/actions and GENA `LastChange` events), RenderingControl:1 (volume/mute) and ConnectionManager:1. Casts accept `http`/`https` streams in the same formats the player decodes; volume is applied digitally so 100% keeps the bit-perfect path untouched.
- **Settings → DLNA Renderer** with a status card (running/offline/disabled), an enable switch and a configurable port. Enabled by default; disabling stops the HTTP/SSDP servers and releases the foreground keep-alive. While enabled, the service stays alive in the LAN-control notification alongside MPD, with the port shown in the notification text.
- Unit tests for the DLNA protocol layer (SOAP/XML parsing, DIDL-Lite, SCPD, SSDP messages, GENA properties/Latency, durations, escaping) and the renderer state machine.

### Build

- `versionCode` 83, `versionName` `3.2.0-beta14`.
- Signed release APK: `Bitperfect-Player3.2.0-beta14.release.apk`.

## 3.2.0-beta13 - 2026-12-18

### Fixed

- **FLAC (and other) internet radio stations failed with "Source error".** The network security config blocked cleartext HTTP for every host except localhost/emulator addresses, despite the manifest declaring `usesCleartextTraffic="true"` (the XML policy takes precedence). Many radio stations, including FLAC streams, are HTTP-only, so OkHttp rejected them with `CLEARTEXT communication ... not permitted by network security policy`. Cleartext is now permitted globally for arbitrary user-supplied stream URLs.

### Build

- `versionCode` 82, `versionName` `3.2.0-beta13`.
- Signed release APK: `Bitperfect-Player3.2.0-beta13.release.apk`.

## 3.2.0-beta12 - 2026-12-12

### Added

- **Monkey's Audio (`.ape` / `.mac`) playback.** The official Monkey's Audio SDK 13.61 is vendored as a decoder-only native library and wrapped by a Media3 extractor that emits raw PCM through the normal bit-perfect pipeline. APE files work from local storage, SMB shares and `content://` documents, including seeking, 8/16/24/32-bit integer and 32-bit float sources, mono/stereo/multichannel files and legacy APE versions. CUE sheets over whole-album APE images play clipped per-track slices. APEv2/ID3 title, artist, album, track and disc tags are read for the UI and MPD library, and `.mac` is accepted wherever `.ape` is.
- **APE link files (`.apl`) and embedded cover art.** Link files resolve their relative source image and block range on local paths and SMB shares; embedded APEv2 front-cover art is attached to direct tracks and all tracks of a CUE album. Folder-art fallback now also checks `Covers/`, `Artwork/` and `Scans/` subfolders.
- Local APE tests (bit-exact PCM, repeated random seeks, 24-bit, float, mono, truncated files, `.apl` ranges, embedded cover art), real SMB APE/CUE playback tests and an MPD/PlaybackService integration test. Verified on both arm64 and armeabi-v7a.

### Fixed

- **First launch after an install could crash with `No System TLS: BKS not found`.** BouncyCastle is now registered before OkHttp initializes its TLS platform.
- **The WavPack descriptor-retention test compared `/proc/self/fd` targets literally**, so it failed when the kernel resolved `/data/user/0/...` to `/data/data/...`. The test now compares canonical paths.

### Build

- `versionCode` 81, `versionName` `3.2.0-beta12`.
- Signed release APK: `Bitperfect-Player3.2.0-beta12.release.apk`.

## 3.2.0-beta10 - 2026-11-27

### Fixed

- **Android 11 hid the USB DAC "Always open …" checkbox, so the USB permission dialog returned after every DAC power cycle.** Android 11's `UsbDescriptorParser` treats *any* UAC Input Terminal as a capture path — including the USB-streaming terminal that every playback-only DAC exposes — so `UsbConfirmActivity`/`UsbPermissionActivity` show the "This app has not been granted record permission but could capture audio…" warning and skip the "Always open" checkbox entirely. There was nothing to tick: the view was never added. The app now declares `RECORD_AUDIO` with `maxSdkVersion="30"` and adds **Settings → USB DAC → Microphone Permission** with an explanation that the app never records and the grant is only used to let Android persist the DAC choice. `PlaybackService` and `UsbAttachActivity` also point at that option when the permission is missing. Android 12+ is unaffected (its parser distinguishes playback-only DACs, and the permission is not requested there). Once granted, tick the USB dialog's checkbox once and the existing default-handler path remembers the DAC.

### Build

- `versionCode` 79, `versionName` `3.2.0-beta10`.
- Signed release APK: `Bitperfect-Player3.2.0-beta10.release.apk`.

## 3.2.0-beta9 - 2026-10-30

### Added

- **The embedded MPD server is discoverable over mDNS.** It now advertises itself on the LAN as `_mpd._tcp` — the same service type MPD/Avahi clients use — so Bitperfect Remote's **Scan network** action finds the player automatically instead of needing its address typed in. The advertisement carries the configured port, the reported MPD version and whether a password is required. It follows the **LAN Player Control** setting **Discoverable via mDNS** (on by default) live, starts only after the MPD socket is bound, and retries if Android's NSD service is not ready at boot or rejects the registration. A failed registration never affects the MPD server itself.

### Build

- `versionCode` 78, `versionName` `3.2.0-beta9`.
- Signed release APK: `Bitperfect-Player3.2.0-beta9.release.apk`.

## 3.2.0-beta8 - 2026-10-30

### Fixed

- **Stations whose playlist entry is a PLS/M3U link could not be played from a loaded playlist.** Radio directories often list a station as a small document (`…/listen.pls?sid=1`) rather than the stream itself. ExoPlayer fed that text to its audio extractors and failed with "Source error" (`UnrecognizedInputFormatException`), while direct stream entries in the same queue played normally. `AppDataSource` now follows `.pls`/`.m3u` links to the stream they name on the loader thread (32 KiB prefix, 6 s timeout, at most two hops), keeping the item's original mediaId so ICY metadata and saved queues stay matched to the station. HLS manifests are deliberately not expanded, and any resolution failure falls back to the original URL. New `StreamPlaylistParser` with unit tests. Verified on the Shield: all four `.pls` entries in the test queue now play.

### Build

- `versionCode` 77, `versionName` `3.2.0-beta8`.
- Signed release APK: `Bitperfect-Player3.2.0-beta8.release.apk`.

## 3.2.0-beta7 - 2026-10-29

### Added

- **Waveform Type → Disabled**, with the separate Waveform Animation option removed (the chosen type animates itself). The brand mark also gets its periodic light sweep, and the Now Playing seek bar shows a clear focus halo.

### Fixed

- **Now Playing cut off the audio output status while playing over Bluetooth.** In USB-driver mode with no DAC claimed, the header above the title reads e.g. "TRACK 3 OF 12 · ANDROID AUDIO · NO USB DAC", and `fitHeaderBesideBrand` capped it at the brand mark's left edge whenever the two were within 16 dp vertically — even when the header sat entirely below the mark. On a 960×540 dp TV that left about 300 dp of the column's ~500 dp for the line, so the status was ellipsized somewhere in "NO USB DAC". The header now only stops short of the mark when their rows actually overlap, and wraps to a second line at a phrase boundary rather than ellipsizing when it must, so the full output path stays readable.
- **Now Playing kept the last track on screen after clearing the playlist.** `Player.clearMediaItems()` leaves Media3's last `mediaMetadata` in place, and `updateUI()` trusted it: the header dropped the track number, but the title, artist and format pills still described the removed track. With no current item the screen now shows "Nothing Playing", hides the artist row and album art, clears the format pills, zeroes the seek bar and times instead of showing "∞", and stops the progress poller (it restarts on the next play).
- **Storage browser navigation and titles:** the rows keep D-pad focus when they rebuild, Back stops at the browser's mounting root instead of climbing to `/`, and internal-storage/USB volumes show friendly names. Opening the now-playing queue scrolls to the playing track.

### Changed

- **Debug Log defaults to off,** with a one-time migration from the old implicit-on state.

### Build

- `versionCode` 76, `versionName` `3.2.0-beta7`.
- Signed release APK: `Bitperfect-Player3.2.0-beta7.release.apk`.

## 3.2.0-beta6 - 2026-10-24

### Fixed

- **A CUE sheet over a FLAC without a SEEKTABLE could take minutes to start track 2, or appear hung.** Seeking in such a FLAC is a binary search for a frame header, and Media3's seeker peeks **one byte at a time**; `SmbDataSource` forwarded every 1-byte peek as its own SMB request, each taking ~0.7 s on the Shield's Wi-Fi. The seek never got through the header scan, so the player sat in `BUFFERING` even though the file and share were fine (the same thing happened on a manual seek into the whole-album file). `SmbDataSource` now reads 256 KiB ahead and serves those small peeks from memory, turning a whole scan into one SMB read. Verified on the Shield: the Dance Boy CUE's tracks 2 and 3 and The Spinners WavPack CUE's track 2 now start in about two seconds.

### Build

- `versionCode` 75, `versionName` `3.2.0-beta6`.
- Signed release APK: `Bitperfect-Player3.2.0-beta6.release.apk`.

## 3.2.0-beta5 - 2026-10-23

### Fixed

- **WavPack (`.wv`) resume, and every CUE track over a `.wv`, started from the beginning of the file.** Media3 calls `Extractor.seek()` right after `init()` on a fresh load, before the decoder (and its sample rate) is open. The extractor resolved the target there anyway, and with `sampleRate == 0` it threw `timeUs` away and set the restart offset to `position` (0) — resuming at 3:00, or playing track 2 of a CUE sheet, decoded from 0:00 up to the target instead of seeking. The target is now stored as `pendingSeekTimeUs` and applied in `read()` once the rate is known (the same pattern as `SacdMediaExtractor`), and it stays pending if the seek's I/O fails, so media3's retry still seeks.
- **A whole `.wv` file was decoded into RAM in one pass.** The extractor reads through its own `SacdRandomAccess` and never consumes bytes from the Media3 `DataSource`, so `ProgressiveMediaPeriod`'s `currentInputPosition` stayed at 0 and its load throttle (`currentInputPosition > position + 1 MB`) never closed — the loader kept pulling decoded PCM, ignoring `LoadControl`. A new `WavPackProgressiveMediaExtractor` wrapper (the same shape as `SacdProgressiveMediaExtractor`) advances the reported position by the size of each produced sample, which paces loading through `LoadControl`. It also keeps one extractor across reloads/seek retries and **closes the handle in `release()`** — every `.wv` used to leak its `RandomAccessFile`, `AssetFileDescriptor` or SMB handle.
- **A CUE sheet over local FLAC files played track 1 from `0:00` on every track in "Bit-perfect (USB driver)" mode.** `UsbAudioSink` routed any local `.flac` to `NativeAudioEngine`, which addresses the file by byte offset and cannot honour a `MediaItem`'s `startPositionMs`/`endPositionMs`; `NativeEngineAwareLoadControl` at the same time blocked the `ClippingMediaSource`, so each track started at the beginning of the whole-album file and ran past its CUE end. Clipped items now stay on the ExoPlayer clipping path (`UsbStreamingThread`, still bit-perfect integer PCM). Unclipped FLAC is untouched: the native engine and gapless transitions behave exactly as before.
- **Folder artwork (`cover.jpg`, `folder.jpg`, …) was never found when the folder name contained a space or non-ASCII character, and never for SACD ISO tracks.** `Uri.fromFile()` percent-escapes paths, and the art lookup stripped `file://` without decoding, so `File()` looked for a folder literally named `Pink%20Floyd`. Playlist entries had the same problem (`file://…/a%20b.flac` was re-encoded to `%2520`). Paths are decoded now (`Uri.path`), and SACD items resolve the source ISO/share embedded in their `sacd:` mediaId before the lookup, so art is found beside the ISO.
- **MPD song-ID commands acted on the wrong track after a queue edit.** `playid`, `seekid`, `deleteid`, `moveid` and `swapid` resolved the id through `posOfId()` *before* `syncIdsIfNeeded()` had reconciled the local id list with the player timeline, so a stale position was used — and two `deleteid`s in one `command_list_begin` block could delete the wrong entries. The sync now runs inside the same main-thread hop as the action.
- **MPD `albumart` could return the currently playing song's cover for a different queue entry**, because the online fallback read metadata from `currentMediaItemIndex` without checking that the requested URI was that item. The fallback now only answers for the track that is actually playing. SMB artwork paths are percent-decoded (jcifs does not decode them) and SACD mediaIds unwrapped.
- **MPD `close` did not close the connection:** a generic `catch (Exception)` preceded `catch (CloseSignal)` in the client loop (and in `idle`), so the close signal was turned into an ACK. `CloseSignal` is now caught first, so `close` ends the session as the protocol says.
- **MPD `delete` / `deleteid` removed the wrong span, or failed outright, for every entry past the first.** `Player.removeMediaItems(fromIndex, toIndex)` takes an *exclusive range*, but `delete` passed `(from, until - from)` and `deleteid` `(pos, 1)`. Media3 asserts `toIndex >= fromIndex`, so deleting the currently playing track (or any entry at position ≥ 1) answered `ACK 52 error` and removed nothing — only position 0 happened to work. Both commands now pass the exclusive range. A failed MPD command also logs the underlying exception, instead of surfacing only the generic ACK.
- **A direct `AudioTrack` that failed to initialize left the fallback silent.** `play()` runs while the sink is in direct mode and only starts the direct track, so `fallBackToMedia3Sink()` configured the delegate without ever calling `delegate.play()` — the rest of the track played into a configured but paused `AudioTrack`.
- **The Playlists row was cleared and re-scanned on every player event.** `MainFragment`'s `Player.Listener.onEvents()` called `updatePlaylistRow()`, which empties the adapter (dropping D-pad focus) and walks every configured local/SAF folder in the background on play, pause, buffering and every ICY metadata update. Playlist contents are now refreshed by row loads and library scans only. The `auto_scan` default is also consistent (`true`, as `MainActivity` writes) instead of reading `false` in the fragment's display and toggle.
- **Smaller fixes:**
  - Adding a single file from a SAF (`content://`) folder queued it without its tags; it now reads them like the per-file branch.
  - Clicking an SMB playlist in the Playlists row used `SmbContext.get()` instead of the share's own credentials, so authenticated shares failed.
  - The "LAN Player Control" Settings card was refreshed by hard-coded index 9; it is found by title now, like the other cards.
  - Credentials typed for an SMB network scan are carried into the credentials dialog instead of being dropped.
  - `MainFragment.getMimeType()` and the queue restored by `PlaybackService` now use `PlaylistParser.mimeTypeFor()`, so `.wv`, `.dsf` and `.dff` keep a MIME type across a restart.
  - Now Playing's internal browser lists `.dsf`/`.dff`, gives `.cue` the playlist icon, and parses local `.m3u`/`.pls` through `PlaylistParser` (attributes after the duration are no longer taken from the first comma).
  - `DebugLog` masks the whole `MPD <- password …` argument, including quoted passwords containing spaces.
  - `DebugLogServer` serves each HTTP client on its own thread, so an idle browser preconnect socket no longer stalls `/log` and `/status` for 5 s.
  - `SmbDataSource.open()` clamps `fileLength - position` to ≥ 0; a position past EOF produced a negative remaining count.

### Build

- `versionCode` 74, `versionName` `3.2.0-beta5`.
- Signed release APK: `Bitperfect-Player3.2.0-beta5.release.apk`.

## 3.2.0-beta3 - 2026-10-18

### Added

- **Now Playing shows the audio output in use.** The header above the title now reads e.g. "TRACK 3 OF 12 · USB AUDIO DRIVER" — "USB Audio Driver", "Bit-perfect Android" or "Standard Android" for the selected mode, or, while playing, the path actually in use when it differs: "Android Audio · no USB DAC", "· USB permission needed" or "· USB driver not active" when USB-driver mode fell back to the Android path, and "Android Audio · resampled" when "Bit-perfect via Android" got no BIT_PERFECT mixer (Android 14+; `BitPerfectManager.lastTrackBitPerfect`). It is refreshed with the position ticks, since the driver claims or loses the DAC without a player event (`PlaybackService.outputPathLabel`). The header stops short of the brand mark when a two-line title brings the text column up to its rows.
- **Now Playing shows the brand mark and opens with play/pause selected.** The main menu's logo + "Bitperfect / PLAYER" wordmark is now a reusable `BrandMark` view (`BrandTitleView` wraps it); Now Playing shows it in the same top-right spot (same insets, so it does not jump between screens), recoloured with the theme. Opening Now Playing puts the D-pad selector on play/pause (`focusedByDefault` plus an explicit request) — previously Android picked the first focusable view, the seek bar — and returning to the screen with nothing focused puts it back there.
- **Settings → USB DAC → Remember DAC Permission (on by default).** Android drops a USB grant whenever the DAC goes away — a power cycle, a replug, or a re-enumeration — so the permission dialog came back each time. An app cannot make a grant permanent itself; Android does it only when the user ticks "Always open … when <DAC> is connected" in its own dialog, and offers that only to an app with an activity whose `USB_DEVICE_ATTACHED` filter matches the DAC. Android then stores the app as the DAC's default handler and, on every later attach, grants the permission by itself and starts that activity. The filter moved from `MainActivity` to a new invisible `UsbAttachActivity`, so an attach no longer pulls the UI to the front while the app is running (it still opens the player when the app is not running, as before). The setting enables or disables that component (`DacPermissionMemory`): off, Android neither offers "Always open" nor grants anything on attach. With it on, the service shows a Toast telling the user to tick the box whenever it raises the permission dialog, and the USB DAC dialog now shows whether permission is currently granted. Defaults stored for the old `MainActivity` keep working: Android keys them by package, not activity.

- **USB route diagnostics for "Android audio is silent after the USB driver until the DAC is power-cycled".** The driver's force-claim of the AudioControl interface tears the DAC's ALSA card down, and the hand-back's `USBDEVFS_RESET` re-creates it; Android sees neither as a USB detach/attach, so its audio policy keeps routing to the address it learned at the last real attach (`card=N;device=M`). If the card comes back under another number (the 3.2.0-beta1 Xiaomi log: `card=2`, rejected by the policy as an unknown address) or without its playback PCM (the SHIELD's missing `pcmC0D0p`), every Android-path `AudioTrack` routes to a device that no longer exists. The device snapshot now prints each output's `address`, the kernel's `/proc/asound/cards` and `/dev/snd` (or why they are unreadable), and a `USB route:` verdict — `OK`, or `STALE ROUTE` with both sides. It is logged before the driver claims the DAC, when it takes and hands it back, 3 s and 10 s after a hand-back, before the player is rebuilt on an output-mode switch, and on the exit path. In a system-audio mode a stale route also raises a one-time Toast telling the user to power-cycle the DAC, instead of silent playback.

### Fixed

- **Resuming a FLAC file from an SMB share took a long time.** Two causes, both on the resume path:
  - *Every seek step re-opened the file on the server.* ExoPlayer re-opens its data source for each seek inside a file, and a FLAC file without a SEEKTABLE is seeked by binary search — dozens of open → read → close cycles to reach the saved position. `SmbDataSource.open()` created a new SMB file handle each time (create, query size, close: several round trips per step). The open handle and its size are now parked for 5 s after `close()` (`SmbHandleCache`), and a re-open of the same file reuses them and only moves the read position. A handle whose read failed is never reused; one the server dropped is replaced by a fresh open. Each open is logged at debug level with "new"/"reused" and its duration.
  - *The resumed queue was started twice.* 1.5 s after the service starts, `checkAndResetUsbAudio("startup")` reset the sink whenever a DAC was present — stopping the queue the UI had just resumed and preparing it again, so the whole open + seek ran a second time. In "Bit-perfect (USB driver)" mode that reset has nothing to do (the player was just built, and its sink claims the DAC on the first track), so it is skipped; a DAC found late by the startup probe still gets it.
- **Settings → Player Color Scheme looked like it had only 7 themes.** The picker opened with the active theme scrolled to the *top* of the list; with a Pure Black theme active (the default "Pure Black with Grey" is 15th of 21) the list could only scroll as far as its end, so the dialog showed exactly the seven Pure Black themes and nothing hinted that the fourteen tinted ones were above. The active theme is now centred, so themes show above and below it.
- **Settings → Debug Log had no way to turn sharing on, and Settings → USB DAC showed none of its options.** Both dialogs used `AlertDialog.Builder.setMessage(…)` together with `setAdapter(…)`, but `AlertController.setupContent()` only adds the list when *no* message is set — so the explanatory text was shown and every option ("Share Over Wi-Fi", "View Last 200 Lines", "Clear Log"; "Reset Audio Sink", "USB Reset On Release", "Remember DAC Permission") silently disappeared. New `showMessageOptionsDialog()` puts the message in a non-focusable header of the options list, with D-pad focus on the first option; both dialogs use it.
- **Main menu: the wordmark in the top-right corner read "Bitper".** `BrandTitleView` added the wordmark to its vertical text column without layout params, and a vertical `LinearLayout`'s default is `MATCH_PARENT` wide. In a `wrap_content` column that resolves to the widest *other* child — the letter-spaced "PLAYER" tagline — so the single-line wordmark was measured to that width and cut off. It now wraps its own text.
- **Settings → Debug Log: capture can be switched on and off.** "Debug Log: On/Off" is the first option of the dialog (on by default, as capture always was) and is remembered across restarts: off stops the logcat reader and closes the file, keeping what was captured until it is cleared; turning it off also stops Wi-Fi sharing, and turning sharing on turns capture on. The Settings card shows "Off", "On — N lines, not shared", or the sharing URL. `DebugLog.isEnabled()` / `setEnabled()`; switching back on does not re-add the startup tail.
- **Updating the Debug Log card replaced the "USB Reset On Release" card.** Settings cards were addressed by hard-coded positions, and `SETTINGS_DEBUG_LOG_INDEX` was 12 where the card is 11 — every refresh of the Debug Log subtitle overwrote "USB Reset On Release" with a second "Debug Log" card. Cards are now found by title (`replaceSettingsCard`).
- **"Bit-perfect (USB driver)": the DAC permission dialog appeared after playback had already started.** `PlaybackService.onCreate` asked for the DAC with a fire-and-forget `requestPermission()`, and nothing waited for the answer: `MainFragment`'s auto-resume started the queue and opened Now Playing as soon as the controller connected, so the first track was configured without the driver (system AudioTrack fallback) and the dialog came up over — or behind — music that was already playing. Granting it only logged a line, so that track stayed on the fallback. The service now tracks the outstanding request (`usbPermissionPending`), auto-resume waits on `PlaybackService.runWhenUsbPermissionSettled` (re-reading the player state when it runs), and the startup sink reset is deferred while the dialog is up. A grant re-negotiates the sink if anything was already prepared (`checkAndResetUsbAudio("USB permission granted")`), so a play from MPD or a remote during the dialog moves onto the driver too. A DAC found late by the startup probe now gets its own permission request, which it previously never did. A 60 s timeout lets auto-resume go ahead if the dialog never reports back.
- **…and the USB driver's own sink raised the same dialog mid-track.** `UsbAudioSink.configure()` called `requestPermission()` whenever it found an ungranted DAC — i.e. as a track started, so the dialog always came up after playback had begun, and its result was only logged, leaving that track on system audio. After a denial it asked again on every track. New `UsbAudioSinkConfig.requestPermissionOnConfigure` (default `true`, so the library's behaviour is unchanged for other hosts); the app sets it to `false` and the service is now the only place that asks — at service start, when the startup probe finds the DAC late, and when a DAC is plugged in while the service runs (`USB attach`, before anything plays on it). On a hot-plug, Android's own "open with" prompt for the `USB_DEVICE_ATTACHED` filter may show as well if "always" was never ticked.

### Build

- `versionCode` 72, `versionName` `3.2.0-beta3`.

## 3.2.0-beta2 - 2026-10-16

### Fixed

- **Main menu brand read "BitPerfect" instead of the app's "Bitperfect".** The top-right wordmark (`BrandTitleView`) and the Android TV launcher banner (`app_banner.png`, all three densities) rendered the camel-cased "BitPerfect", while the app name (`strings.xml`'s `app_name`), the About dialog, the screensaver and the media notification all use "Bitperfect Player". Both now read "Bitperfect" to match.
- **"Bit-perfect (USB driver)" cut off the last ~1.5 s of the queue for everything played through the ExoPlayer pipeline** (SMB shares, WAV, WavPack, DSD — anything not handled by the native FLAC engine). The wrapped delegate never creates an AudioTrack in this mode, so its `isEnded()` was true the moment the last buffer was handed over, while up to 16 decoded buffers still waited in `UsbStreamingThread`'s queue. The player went to `STATE_ENDED`, stopping the renderer froze the queue (`pauseStreaming()`), and the idle hand-back discarded it. `UsbAudioSink.isEnded()` now reports "not ended" until that queue has played out, with a 2 s stall guard so a queue that stops draining can never hold the player out of `STATE_ENDED`. `STATE_ENDED` and the DAC hand-back therefore arrive about 1.5 s later than before — when the music has actually finished.
- **USB driver: some source/DAC bit-depth pairs skipped the track or played silence.** The native FLAC engine and the raw PCM path only converted 16→32 and 24→32. On a DAC whose best alt setting uses a 3-byte subslot, a local 16-bit FLAC made the engine stop on its first frame, which the sink read as "track finished" and skipped; 16/32-bit WAV and WavPack were dropped as silence. Added a lossless 16→24 pad to both paths. The engine now refuses, at creation, any depth it cannot pad losslessly (e.g. 24-bit FLAC on a 16-bit-only DAC), so that track plays through the ExoPlayer pipeline instead of being skipped. The raw path converts the remaining pairs instead of dropping them; narrowing (source deeper than the DAC's best format) is rounded and logged as `NOT bit-perfect`, since the DAC cannot take those bits. Existing 16/24/32-bit sources on 32-bit-container DACs take exactly the same code as before.
- **"Bit-perfect via Android" lost the BIT_PERFECT mixer after the queue ended and playback resumed from a seek.** `PlaybackService` clears the preferred mixer attributes on `STATE_ENDED` (so other apps are not blocked), but the sink kept its direct AudioTrack; seeking back into the ended queue reused that track without re-applying the preference, so it could play through the resampling system mixer. `BitPerfectManager` now counts real clears (`clearGeneration`) and `updateAudioTrack()` reports whether a BIT_PERFECT mixer was set; `BitPerfectAudioSink.flush()` recreates a track whose preference was cleared under it, so the next buffer re-applies it (`Mixer preference was cleared under the live track — recreating it on flush` in the log). Costs a short gap, only in that case.

### Build

- `versionCode` 71, `versionName` `3.2.0-beta2`.

## 3.2.0-beta1 - 2026-10-16

### Fixed

- **"Bit-perfect (USB driver)" stopped the player about a second into every track, with the DAC handed straight back.** Nothing in the app was stopping it: no `Player error` was ever raised, and none of the service's seven `stop()` call sites fired. Instrumenting `MediaSession.Callback.onPlayerCommandRequest` and then taking a stack trace showed the caller:
  ```
  MediaSessionStub.stopForControllerInfo(MediaSessionStub.java:664)
  MediaSessionImpl.lambda$applyMediaButtonKeyEvent$32$(MediaSessionImpl.java:1355)
  MediaSessionImpl.applyMediaButtonKeyEvent(MediaSessionImpl.java:1360)
  ```
  a **`KEYCODE_MEDIA_STOP` media-button event**, delivered from a *virtual* input device (`deviceId=-1`, `source=0x0`, intent `android.intent.action.MEDIA_BUTTON`), which Media3 faithfully turns into `Player.stop()`. The box emits it on its own a second or two into playback — the usbdevfs claim changes the audio device state, and the vendor framework reacts. `onMediaButtonEvent` now logs the event (action, key code, device name, source) and **consumes `KEYCODE_MEDIA_STOP`**, so it is never translated into a stop. On-device: bit-perfect 44.1 kHz playback of internet radio now runs indefinitely, with `Media button STOP ignored` in the log where the stop used to be. A genuine Stop key from a remote will no longer stop playback — the right trade for a stereo player, but a deliberate behaviour change.

### Added

- **Settings → Debug Log: read the app's log with no adb, so the USB DAC can stay connected.** On several Android TV boxes — the Xiaomi TV Box S 2nd/3rd Gen, Mi Box 3, and others — the single USB-A port is wired to an OTG-capable PHY, and enabling **USB debugging** (or adb at all: see the notes below) flips that port from host to device/gadget mode so `adbd` can talk to a PC; the DAC simply disappears from the bus. There is no software fix, because the port can only be one of the two at a time, so the log has to leave the box another way. `DebugLog` reads the app's own logcat (an app may always read its own UID's lines without `READ_LOGS`) into a 4000-line ring buffer and mirrors it to a rotating `debug.log` (2 MB, one backup) in the app's external files dir — reachable at `Android/data/com.github.antoxa78.bitperfectplayer/files/debug.log` from the app's own browser or any file manager, and read back after a crash, since the ring buffer is per-process. `DebugLogServer`, off by default, serves the same buffer over Wi-Fi on port 6790 (`/` an auto-refreshing HTML viewer, `/log` plain text with `?lines=N`, and `?file=1` for the persisted file rather than the in-memory buffer, `/clear`, `/status`) so the log can be watched on a phone or PC during a USB-audio session. The Settings card shows the URL and line count, and its dialog toggles sharing, shows the last 200 lines on the TV, and clears the log. MPD passwords and `user:pass@` credentials in SMB URIs are scrubbed from every captured line, since the buffer is both written to disk and served over the network.
- **An `Application` subclass (`BitperfectApp`)** so log capture starts at process start — before any activity, service or boot receiver — rather than only once the UI is up, plus a shutdown hook that drains logd (`logcat -d` for this pid) and flushes the file, because the most important lines are the last ones before `System.exit(0)`: the exit path's DAC hand-back verdict and its final device snapshot.
- **Settings → USB Reset On Release**, controlling whether the usbdevfs driver soft-replugs the DAC (`USBDEVFS_RESET`) as part of handing it back, i.e. `UsbAudioSinkConfig.resetOnRelease`. On by default (it is what makes the kernel rebind the system USB-audio driver). Off is available — and documented — for boxes where re-creating the ALSA card costs more than it fixes; see the hardware notes below for what it measured out to.
- **The exit path verifies the hand-back instead of trusting the first callback.** `waitForUsbRebind` no longer accepts `AudioDeviceCallback.onAudioDevicesAdded` as proof: on the Xiaomi box that fires about 7 ms after the release starts — as soon as the framework can see the cached USB descriptor again — while the kernel has not re-probed anything, and Exit then killed the process ~1.5 s later, mid-rebind. It now polls for a USB output device that has **real capabilities** (`sampleRates` non-empty, i.e. the HAL actually enumerated it), reports `rebindVerified=true|false`, waits the same `USB_SETTLE_MS` as normal attach handling, and warns loudly when verification fails.
- **The DAC is released sooner in the paths where nothing can resume.** `onTaskRemoved` hands it back immediately (leaving the app / losing the task), and `STATE_IDLE`/`STATE_ENDED` does too when the queue is empty and there is no play intent — the 1.2 s debounce only earns its keep when a `clear→add→play` station change could resume.
- **`ic_debug_log`** card icon ("console" from Material Design Icons) for the new Settings entry, registered in `CardPresenter` alongside the other card icons.
- **`DebugLogScrubTest`**, covering the credential scrubbers — the buffer is written to disk and served over the network, so a leak there would leave the app.

### Changed

- **The bit-perfect mixer diagnostic no longer overflows logd.** `BitPerfectManager` used to print every supported mixer as `rate/encoding`, which on a USB device is ~112 entries and was silently **truncated at logd's ~4 KB line limit** — hiding the very entries the lookup tests. It now prints the requested format in full (rate, channels, encoding, mask) and, for the device, the **count** of `MIXER_BEHAVIOR_BIT_PERFECT` mixers plus those entries when there are any, which is the number that decides whether a system bit-perfect path exists at all.
- **Debug logging trimmed for shipping:** the per-stop caller and per-command/controller diagnostics added while chasing the bug above are one line each (`stopPlayer from <site>`, `playbackState X -> Y`) with stack traces and per-command detail demoted to `Log.d`, rather than a full stack trace per ExoPlayer command.

### Notes: three hardware findings on the Xiaomi TV Box S 3rd Gen (Amlogic, Android 14)

- **"Bit-perfect via Android" cannot be bit-perfect on this box.** `AudioManager.getSupportedMixerAttributes()` for the DAC lists 112 mixers and **every one is `MIXER_BEHAVIOR_DEFAULT`** — there is no `MIXER_BEHAVIOR_BIT_PERFECT` entry to select, so the Android 14 mixer-attribute path has nothing to request and the stream is resampled to the box's 48 kHz mix. (The format itself matches perfectly: `44100Hz/2ch/encoding=2/mask=0xc` is offered.) The app's own usbdevfs driver is therefore the **only** bit-perfect route on this box, and the concise diagnostic above is what made that certain rather than suspected.
- **adb and the DAC are mutually exclusive.** Bringing up adb makes `adbd` configure the USB gadget, and the OTG port is muxed: the *host* xHCI controller is removed outright — `xhci-hcd-meson.2.auto: remove, state 1`, then `USB bus 3/4 deregistered` — taking the hub, the DAC and everything else on the bus with it. The HAL then logs `audio_hw_hal_usb: [usb_out_open:794] fail to open usb without valid address` in a loop and **every** app falls back to HDMI, the app under test included. This is the "turning on USB debugging disconnects my DAC" report, and it is the reason the Debug Log exists.
- **The usbdevfs claim is effectively exclusive until a reboot.** Once the app has streamed in "USB driver" mode, other apps do not get the DAC back — measured three ways: the claim is released (and `DAC release skipped — driver does not own the DAC` once it is gone), a physical unplug/replug does not restore them, and **disabling the soft-replug does not either** (verified in the log: `USB reset on release is disabled … DAC returned to system`). With the reset *enabled* the kernel side is genuinely restored — `UsbAlsaManager: alsaFileAdded(pcmC2D0p)` and `Adding ALSA device card=2` — but the framework does not track the card that a `USBDEVFS_RESET` re-creates: it logs `UsbAlsaManager: Unknown type file(controlC2) added` and `APM::AudioPolicyEngine/PFWWrapper: setDeviceConnectionState: unknown device address reported (card=2;device=0) for criterion AvailableOutputDevicesAddresses`, leaving the audio policy with a stale device address. `USBDEVFS_RESET` produces a device *reset* (`usb 3-1.1: reset high-speed USB device`), not a detach/attach pair, and only the pair makes the framework rebuild that mapping — which is why a replug or a reboot works and no app-side fix does (there is no API to force a USB detach, and the policy needs `MODIFY_AUDIO_ROUTING`). Practically: use "USB driver" for a bit-perfect session, and reboot before expecting other apps to use the DAC; use "Bit-perfect via Android" / "Standard Android Output" when the DAC has to be shared. Also noted for the record: the DR70 enumerates as `AUDIO_DEVICE_OUT_USB_HEADSET` (handled — the app accepts `USB_DEVICE`, `USB_ACCESSORY` and `USB_HEADSET` everywhere), and at 44.1 kHz its async feedback endpoint reports a stale 48000 Hz (`0x00060000`, +88435 ppm) which the driver rejects and ignores — the `SET_CUR` readback confirms the DAC's clock is correct, so it is log noise rather than a rate error.

### Build

- `versionCode` 70, `versionName` `3.2.0-beta1`. Debug builds also accept `-PTEST_BUILD=<n>` to append a marker to the version (`3.2.0-beta1-debug-9`), because a string of ad-hoc debug builds otherwise all report the same versionName and `Settings → About` cannot tell them apart.

## 3.1.4 - 2026-10-16

### Changed

- Rebuilt and re-signed the release package; no functional changes since 3.1.3.

## 3.1.3 - 2026-10-14

### Fixed

- **Focus on the play/pause button was invisible on "Pure Black with White":** the button is a solid accent disc with a white focus ring on its edge, and that theme's accent is #F5F5F5, so the ring disappeared into the disc. The ring is now drawn outside the disc, with a 3dp transparent gap between them, so it stands against the dark background on every theme. The button grows from 72dp to 76dp so the disc stays about the same size inside the ring.
- **Sidebar section names were cut off ("Local Music Library", "Network Shares (SMB)"):** Leanback's 270dp sidebar left only ~128dp for a label beside its icon. The sidebar is now 330dp wide (`lb_browse_headers_width`), and the rows start 60dp further right to match (`lb_browse_rows_margin_start` 238 → 298dp). The header pill's padding is slightly tighter and stays clear of the sidebar's 12dp fade edge. A label that still doesn't fit (for example with a larger system font size) now shrinks one step at a time down to 13sp before it is ellipsized.

### Changed

- **Now Playing transport buttons:** the focused button now zooms in (×1.15, or ×1.08 for play/pause) on top of its focus ring. Shuffle and repeat when off, and the DAC button with no DAC connected, now dim only their icon. Before, the whole button was dimmed, focus halo included, so focus on those buttons was hard to see.
- **Main-screen cards:** the corner radius is now 8dp instead of Leanback's 2dp, and the focused card gets an accent-coloured ring on top of the zoom and the tinted info area.

## 3.1.2 - 2026-10-12

### Fixed

- **FLAC resume after a pause restarted the track from the beginning (Bit-perfect USB-driver mode, local files):** pausing handed the USB DAC back, which stopped and destroyed the native FLAC decode engine; on resume a fresh engine (positioned at file offset 0) was anchored to the player position captured at the *media-item transition* — 0 for a mid-track resume, since no transition fires — so it seeked itself to `presentationTimeUs - windowOffset = 0` and audio restarted from the file start while the seek bar and time stamp kept showing the true position. The engine's window offset is now anchored to the player position at the moment playback (re)starts, captured on the main thread in `onPlayWhenReadyChanged`: a rebuilt engine seeks to the resumed position (verified on-device: pause at 82.8 s → resume seeks to sample 3,653,596 = 82.8 s).
- **Resuming that same path crashed the player with "Player is accessed on the wrong thread":** the first attempt read `ExoPlayer.getCurrentPosition()` from the sink's `handleBuffer()`, which runs on the playback thread. The anchor is now captured in the main-thread play/resume callback instead (the field stays `@Volatile` for the playback thread to read).

## 3.1.1 - 2026-10-12

### Added

- **Now Playing screen redesign:** an ambient backdrop — a tiny, upscaled copy of the album art so it reads as a soft colour wash — sits behind the UI with a theme-tinted gradient scrim that keeps the cover's colours visible behind the art and darkens towards the text and controls. The text area gets a framed album cover, the info line becomes rounded pills (neutral for station/genre, accent-tinted for codec/bitrate/sample rate), and the transport buttons are theme-coloured discs with a white focus ring on play/pause.
- **The player colour themes live in one place (`ColorThemes`) and every screen derives its surfaces from them.** The original eight schemes keep their ids and meanings, and the palette grows to 21 themes, including new tinted bases (Ocean Teal, Sunset Orange, Arctic Frost, Tube Amp Glow, Midnight Indigo, Crimson Velvet, Lime Pulse, Rose Gold, Cyber Cyan) and new "Pure Black" OLED schemes (Blue, Amber, Purple). Cards, the sidebar, the menu chrome and Now Playing all follow the selected theme, so a new theme is a single entry.
- **Audio Output mode buttons show an icon per mode** (USB driver / bit-perfect Android / standard), shared between the Settings card and the Now Playing DAC button through `PlaybackService` so both always display the same glyph.

### Changed

- **Menu chrome: the Leanback title is replaced by a branded logo + wordmark** whose second half is drawn in the theme accent, and each sidebar section header gets an icon (Now Playing, Actions, Library, Shares, Settings, Recently Played, Playlists, Exit) with an accent pill behind the focused one.
- **Cards get a theme-tinted icon tile and brightened info area**, so each card reads as one surface; the info area warms toward the accent when the card has focus.
- **Waveform bars (Mirrored Bars, Single Bars, Bars with level hold) are narrower** — half their slot width, centred — leaving more space between bars; the dot-based waveforms are unchanged.

### Fixed

- **Seeking with the TV remote did nothing on the Now Playing screen.** Arrow keys change a `SeekBar` through its key handler, which never calls `onStartTrackingTouch`/`onStopTrackingTouch` — so the seek was applied only on touch release and every key press was silently dropped (the progress poller then snapped the thumb back). `onProgressChanged(fromUser=true)` now applies the seek whenever a touch drag is not in progress, ignoring live streams where there is no meaningful position. The progress poller is tracked as a field, so starting/stopping it no longer cancels unrelated one-shot work (the DAC-reset retry, deferred UI refreshes).
- **MPD song IDs were recycled by queue position, so clients could address the wrong song after an edit.** Deleting an entry from `[A#1, B#2, C#3]` made C take id 2 while B's id 2 still appeared to exist, and a reorder could move ids to different songs. The server now keeps a parallel mediaId list and preserves every remaining entry's id (FIFO when the same track appears twice); ids are only allocated for genuinely new entries.
- **`addid` returned a stale or duplicated id.** The id was read from bookkeeping that had not yet seen the insertion (MediaController timeline updates asynchronously), so two `addid` calls in a row could both return id 1. The insertion is now recorded locally when the command runs, and the returned id is the first inserted track's own id.
- **The MPD server could read files outside the music/storage roots and leaked SMB credentials.** `add`/`load` accepted any existing absolute path as a fallback, playlist entries could escape their folder with `../`, and `lsinfo`/`playlistinfo`/saved playlists contained `smb://user:pass@host/...` URIs. Path containment is now enforced everywhere (including playlist entries and playlists themselves), credentials are never emitted or persisted, and a client-supplied `smb://` URI is re-authenticated server-side from the configured share before any SMB I/O.
- **WavPack: the `WavpackSetConfiguration()` encoder routine was being called on the live decoder.** After every 44.1 kHz reopen/seek it zeroed `context.total_samples` and overwrote `stream.wphdr` flags/bits, corrupting float/int32 fixups for the block decoded right after the seek. A mid-file reopen that reports the library's 44100 fallback now only patches the extractor's own sample-rate field from the first-open config.

## 3.1.0-beta13 - 2026-10-04

### Fixed

- **A stop immediately followed by play tore the bit-perfect USB stream down and rebuilt it:** pausing, stopping or clearing the queue handed the DAC back to the system the instant the player reached `STATE_IDLE` — the ordinary station-change / `clear`→`add`→`play` sequence — even when playback resumed milliseconds later, leaving a multi-second silent gap while the stream was reopened and re-negotiated. The pause/idle hand-back is now debounced by 1.2 s and dropped if playback resumes first (on a resume, an active play intent, or entering `BUFFERING`/`READY`). A genuine pause still returns the DAC, just a moment later, and the hand-back paths that must complete at once remain immediate: transient audio-focus loss, screen off/on, output-mode change and process exit bypass the debounce entirely, and a permanent audio-focus loss (`reason=2`/`3`) is released immediately rather than waiting it out.
- **A failed re-claim after an idle release silently downgraded playback to the Android mixer for the rest of the track:** `handleBuffer()` cleared `reclaimAfterIdleRelease` *before* attempting the re-claim, so a single failure fell straight through to `super.handleBuffer()` — AudioFlinger, with its resampler and mixer — with no retry until the next track. The first attempt after a hand-back routinely fails, because the DAC is absent from the device list until its post-`USBDEVFS_RESET` re-enumeration finishes. The flag is now cleared only on success and the re-claim is retried every 150 ms for up to 3 s before it will fall back.
- **USB DAC sample rate handling with the direct USB driver:** per-track rate switching in "USB Driver" mode was resampling 48 kHz tracks to 44.1 kHz while 44.1 kHz and 96 kHz played natively. The driver now reopens the USB stream at the track's native rate for every supported rate (including 48 kHz) when switching tracks with a full stop, instead of letting the rate be fractionally resampled.
- **The driver could stream to a DAC left on the wrong sample rate:** `setSampleRate()` can fail on a DAC whose clock source did not take the rate — the case its own documentation describes, a 48 kHz track shown as 44.1 kHz on a Gustard X16 — and the sink streamed regardless. A DAC on the wrong rate resamples, which is audible as a hard, metallic, depthless signal with no error reported anywhere. The sink now reads the rate back with `GET_CUR` after `SET_CUR` and refuses to stream bit-perfect on a mismatch, falling back to the system audio path instead.

### Changed

- **The per-write `nativeWrite` log is no longer emitted on every call:** a write blocks for roughly half the audio it submits in the steady state — the URB ring is full by design and the call is paced by the DAC — so the `>10ms` threshold fired on every write, about 40 lines a second on the audio thread and into logd. It now logs only genuine stalls (>150 ms), with the once-a-second `Write:` line as the heartbeat.

### Added

- **Diagnostics for the USB path.** An `UsbAudioSink: BIT-PERFECT BYPASSED` warning is logged whenever the Android audio delegate becomes audible while bit-perfect is configured — i.e. the buffer is about to go through the system mixer, which was previously invisible in logs. The native driver now reports DAC clock drift per window as a min/max envelope in ppm, plus counts of samples rejected by the sanity gate and of feedback it could not parse; the float decode path reports its peak level in dBFS and how many samples were hard-clipped past full scale.

### Removed

- **The on-device debug log (`exit_debug.log`) is gone.** The USB hand-back / exit path used to mirror its messages into a small file in the app's external storage so they could be read on the TV without adb. The app no longer writes any log file: the constants, the 50 KB rotation logic and the `appendDebugLog()` helper are deleted, and every former call site emits a plain `Log.i` line to logcat instead. The diagnostics themselves are unchanged — only the on-disk copy is gone.

## 3.1.0-beta11 - 2026-10-02

### Changed

- **The x86 SSE2 code in the DST decoder is gone:** with the APK ARM-only, the SSE2 branches in `libdstdec` were dead weight on every shipped ABI rather than an optimisation on any of them. Removed the `emmintrin.h` include and its `_M_IX86`/`_M_X64`/`__i386__`/`__x86_64__` guard, the `_mm_malloc(…, 16)`/`_mm_free` allocator branch, the CPUID feature probe, and the `ebunch.SSE2` field it fed — that field was written in two places and read nowhere in the tree, so it went with the probe rather than being left as a member whose value no longer meant anything. `MemoryAllocate`/`MemoryFree` now use plain `malloc`/`free`, the path ARM already took; nothing depended on the 16-byte alignment `_mm_malloc` provided, since `dst_fram.c`'s aligned buffers are `__attribute__((aligned(16)))` stack arrays and `buffer_pool.c` does its own `_aligned_malloc`. Also corrected a comment in `unpack_dst.c` that justified a `memset` by pointing at "the SSE2 code"; the `memset` itself stays, as the scalar decoder does read the full prediction order. **No audible or measurable change** — the shipped `arm64-v8a` and `armeabi-v7a` libraries behave identically, and the APK is 4 bytes smaller than beta10's (14,853,747 vs 14,853,751), the difference being the removed `ebunch.SSE2` struct field shifting member offsets.

## 3.1.0-beta10 - 2026-10-02

### Fixed

- **Adding a stored `.pls` or `.cue` playlist over MPD added nothing:** `findPlaylist` matches all four playlist extensions, but `add` and `load` both handed whatever they found to the `.m3u` parser, so a PLS list or CUE sheet resolved to an empty queue. A single `parsePlaylistFile` entry point now dispatches on the extension, which is what the SMB path already did through `PlaylistParser.parsePlaylistStream`.
- **MPD listed stored playlists wrongly:** the root listing's filter was `it.isFile && endsWith(".m3u") || endsWith(".m3u8")`, and `&&` binds tighter than `||` — so a *directory* named `something.m3u8` was reported as a playlist, while `.pls` and `.cue` were never reported as playlists at all. Both listings now use `PlaylistParser.isPlaylistName`, so a client sees the same set the rest of the app treats as playlists.

### Changed

- **The APK is now ARM-only:** native libraries are built for `arm64-v8a` and `armeabi-v7a` only, dropping `x86` and `x86_64` and taking about 1 MB off the download (15,851,173 → 14,853,751 bytes). Those two ABIs only ever served emulators; every real target, including the 32-bit Android TV boxes that the 2.9.1 `INSTALL_FAILED_NO_MATCHING_ABIS` fix was about, is ARM. No decoding behaviour changes — the NEON paths in `dsd_conv.c` and `sacd_pcm.c` are `__aarch64__`/`__ARM_NEON`-guarded with a scalar fallback, which is what the x86 builds already used. **The app will no longer install on an x86 emulator**; use an ARM system image or a physical device.

## 3.1.0-beta9 - 2026-10-01

### Fixed

- **CUE sheets with several `FILE` lines played the wrong audio:** the parser kept only the last `FILE`, so on sheets with one file per track, multi-disc sheets, or EAC "gaps appended" layouts every track pointed at the last file. Each track is now tied to the file that was current at its `INDEX 01` (EAC puts a track's `INDEX 00` in the previous file), and a track that is the last in its file plays to the end of that file instead of being cut at the next file's `00:00:00`. Windows path separators in `FILE` (`CD1\disc.ape`) are normalised.
- **Non-UTF-8 CUE sheets showed garbled titles and failed to find their audio file:** sheets were always read as UTF-8, so the windows-1251/1252 (and Shift_JIS, windows-1255, ...) text common in older rips turned into replacement characters, including in the `FILE` name. Text is now decoded from its BOM (UTF-8/UTF-16), as BOM-less UTF-16, as strict UTF-8, and otherwise as a windows-1251 / windows-1252 code page, chosen from how the high bytes fall in the text.
- **CUE parsing was fragile:** `TRACK  01` (two spaces) became track 0, unquoted `TITLE`/`FILE` values were mangled, a malformed `INDEX` time dropped the whole sheet on the Now Playing screen, and data tracks (`TRACK 02 MODE1/2352`) were mapped onto the audio file. Each of these is now handled per line; a track with no `INDEX 01` uses its first `INDEX`.
- **CUE tracks over WavPack/DSF/DFF files played the whole file:** clipping is applied by `DefaultMediaSourceFactory`, which those formats bypass. `SacdMediaSourceFactory` now wraps its WavPack, DSD-file and SACD sources in a `ClippingMediaSource` when the item is clipped.

### Changed

- **One CUE parser:** the Now Playing screen and the MPD server had their own copies that had drifted (MPD dropped artist and album). All three callers now use `PlaylistParser.parseCueFromStream`, with parsing and decoding in the Android-free `CueSheet` (unit tested in `CueSheetTest`). CUE tracks also carry their track number and album artist. `mimeTypeFor` is shared too and now covers `.wv`, `.dsf` and `.dff`.

## 3.1.0-beta8 - 2026-09-27

### Fixed

- **Back closed the folder browser instead of going up a folder:** Back in the browser only went up where the platform can derive a parent, and even there it walked out of what the user had opened. It is now the same in every browser: one folder up per press, and closing at the root of what was opened. The SAF browser (local storage) could not go up at all — a tree URI has no parent URI — so the folders above the current one are now carried down the recursion and replayed on Back. SMB stops at the root of the share rather than climbing to `smb://host/`, and the file-storage browser stops at internal storage (or a USB drive) instead of stepping up into the virtual `/storage/emulated` listing. The dialog's own Back button and the remote/phone Back key now do the same thing: Back *cancels* a dialog while the buttons `dismiss()` it, so the key was only ever reaching the default cancel-and-close path, and it is now routed to the same handler via `setOnCancelListener` — which is also the only hook that fires under predictive back, where a key listener never sees `KEYCODE_BACK` at all. Since these dialogs are no longer cancel-on-touch-outside, a stray tap while browsing can no longer silently drop a level of the tree.
- **A folder added from local storage did not start at its first track:** after scanning, the queue was re-sorted by a leading number in each track's *title*. For local files the title comes from the tags ("There is More to this World"), which normally carry no number, so the whole folder fell back to alphabetical-by-song-name and `01 There is More to this World.flac` could land anywhere. SMB folders only worked by accident, since their titles are the file names. Folders are now walked in natural file-name order (`2` before `10`, files before sub-folders, `Disc 2` before `Disc 10`) and the queue keeps that scan order — which also stops CUE sheets and SACD ISOs inside a folder from having their tracks reshuffled alphabetically by title. Applies to local (SAF and file-path) and SMB folders in the browser, and to Add All / Replace All on the Now Playing screen.

### Changed

- **Local folders follow the tags' track numbers when every track has one:** a folder whose file names carry no number (`There is More to this World.flac`) but whose tags do now plays in disc-then-track order. The rule is per folder and all-or-nothing — if any audio file in the folder lacks a track-number tag, or the folder contains a playlist, CUE sheet or ISO, it keeps file-name order, so untagged tracks never land in an arbitrary place. Tracks sharing a number keep file-name order among themselves. Track and disc numbers are now also set on each queued item's metadata. SMB folders stay on file-name order: their tags are not read while scanning, and reading every file's header over the network would make adding a large folder slow.

## 3.1.0-beta7 - 2026-09-26

### Added

- **WavPack (`.wv`) playback:** `.wv` was already listed as playable in the browser, the library and the track picker, but nothing could actually play it — media3 has no WavPack extractor — so a listed `.wv` either failed outright or, worse, appeared to play. Decoding is `com.tianscar.javasound:javasound-wavpack` 1.4.0, a pure-Java port of the reference unpacker, rather than vendoring libwavpack and a JNI layer for it. The extractor owns its I/O outright, because neither API on either side of it can seek: media3 1.5.1's `ExtractorInput` has no seek, and `javasound-wavpack` has no seek API of its own. Seeking therefore closes the decoder, reopens it on a stream starting exactly at a block boundary, and decodes-and-discards the remainder of that block. Block headers are parsed as the bytes flow past, so the map from byte offset to first sample is built for free during ordinary playback and a seek into already-played territory is exact with no I/O at all. A seek past that recorded prefix bisects the byte range, using the block-resync scan as a monotonic oracle — an earlier estimate-and-walk scheme cost reads in proportion to the jump distance (a 40-minute seek began decoding at 1.5 MB), whereas bisection is flat at ~150–190 reads however far the jump. `GetSeekPoints`, which may run on the app thread, stops at the estimate and never pays for the search.
- **Playlists (`.m3u`, `.pls`, `.cue`) on SMB shares over MPD:** `add smb://host/share/list.m3u` and `load smb://host/share/list.m3u` now work, so playlists no longer have to be copied to local storage first. `lsinfo` on an `smb://` directory reports a playlist as a playlist rather than as a plain file, so clients list it in the right place, and entries in a playlist read from a share may be relative paths, absolute local paths, or further `smb://` URIs — all three resolve against the playlist's own location. The three playlist parsers moved out of `MainActivity` into `PlaylistParser` so the MPD server and the UI share one implementation.

### Notes

- WavPack bit-exactness is verified per block rather than taken on trust: decoding each of a 300 MB / 44.1 kHz / 16-bit test file's 5373 blocks individually reproduces the CRC stored in that block's header, 5373 of 5373 matching across 118,463,772 samples. Seeking was fuzzed with 200 randomised targets into unexplored territory (200/200 landing exactly, ≤189 reads) and confirmed on-device, with seeks landing on byte offsets identical to host predictions. `WavpackGetNumErrors()` is reported but deliberately not treated as an integrity signal: this port seeds its running block checksum once per open and never resets it between blocks, so a file that decodes perfectly still reports a handful of errors across a full playthrough. Each block's own stored checksum, which the encoder reseeds per block, is the check that means something.
- A clean WavPack playthrough therefore ends with a `decoder reported N error(s)` warning from `WavPackExtractor`. On files that are in fact intact this is the library's own bookkeeping, and the log says so; it is left in place because on a genuinely damaged file it is the only integrity signal available.
- WavPack 5.x is untested rather than known-broken: the Java port nominally declares stream versions 4.2–4.16, and no 5.x sample was available to check against. 4.x is confirmed working.

### Fixed

- **A path containing a space in an `smb://` URI was reported as `%20` and not found:** percent-escapes are now decoded on the way in, since jcifs does not do it itself. This is deliberately receive-side only — per the MPD protocol an argument containing a space is to be wrapped in double quotes (which `tokenize()` already handles), and response values are raw text after `NAME: ` where a literal space is unambiguous. Percent-encoding outgoing URIs would only surface `%20` in clients instead of a readable path.

## 3.1.0-beta6 - 2026-09-25

### Fixed

- **No sound in other apps after Bitperfect Player gives the USB DAC back (on Exit, on pause, or when another app takes audio focus):** in "Bit-perfect (USB driver)" the driver takes the DAC's USB audio interfaces with `force=true`, which detaches the kernel's `snd-usb-audio` — and every other app is silent for exactly as long as that claim lasts. Three separate holes let the claims outlive the moment they should have been dropped:
  - The claims are taken in `configureUsbBitPerfect()`, which the deferred cross-rate reconfiguration calls directly on its own thread, bypassing `configure()`. The service only learned about them through a `configure()` callback, so after a sample-rate switch it believed the driver no longer held the DAC for the rest of the track: it kept no foreground service (so the system could kill the process mid-stream), and the pause/idle/Exit hand-backs all skipped. Ownership is now also read from the sink itself (`UsbAudioSink.ownsUsbDevice`), and the sink reports it from the one place the claims are taken.
  - Another app taking *transient* audio focus leaves `playWhenReady` true, so `onPlayWhenReadyChanged` never fires and the driver kept its exclusive claims — the app that had just taken focus was silent. `onPlaybackSuppressionReasonChanged` now hands the DAC back (without stopping, so this player can regain focus and resume), and the sink re-claims the DAC on the next buffer.
  - Exit killed the process while a hand-back was still running. Ownership is reported as gone at the very *start* of a hand-back, but the claims are only dropped at the end, so `System.exit(0)` took the release thread down with it, the claims were never dropped, and the DAC's kernel driver stayed detached until a physical replug. Exit now waits for an in-flight hand-back (bounded, so a stuck release cannot hang it) and leaves the rebind itself alone in that state. A sink torn down without a hand-back first (`release()`) no longer leaks the claims either.

  The hand-back sequence itself is unchanged (release → `USBDEVFS_RESET` → close, plus the root-only sysfs unbind/bind fallback). On-device investigation showed the alternatives are not better: on a locked SHIELD TV (kernel 4.9) `USBDEVFS_CONNECT` returns `EBUSY` in either ordering, and releasing without the reset leaves the streaming interface deterministically unbound — no `pcmC0D0p`, so the audio HAL's `proxy_open()` fails and other apps are left on a stale route (bad enough to take `audioserver` down with it). The bus reset is the only rebind available without root and is kept.

### Added

- **Other-app audio routing in the debug log:** on the way out of a DAC hand-back, the debug log now records whether other apps can be expected to make sound on the returned DAC — Android TV's "USB Match content audio resolution" switch (`Settings.System usb_audio_mcar`, read only, never written) together with the DAC's advertised encodings. A DAC that advertises no 16-bit profile plus that switch on is the combination that makes 16-bit apps fail `createTrack()` with `-38`, so it is called out with the switch name and the fix. The exit-path log also carries the `USBDEVFS_CONNECT` errno, which is the actual reason a re-bind did or did not take.

## 3.1.0-beta5 - 2026-09-24

### Fixed

- **No sound after switching to another app that plays audio:** on Android TV, media3's own foreground notification is dropped during buffer/end-of-stream transitions and on audio-focus loss, so the service ended up in the cached state and the system killed the process. If that kill landed while the usbdevfs driver still held the DAC (or before the async `USBDEVFS_RESET` hand-back finished), the DAC's kernel driver was left detached and nothing had sound until a physical replug. The service now keeps its own foreground notification whenever the USB driver owns the DAC or a hand-back is in flight, so the process can no longer be killed mid-stream/mid-reset.

## 3.1.0-beta4 - 2026-09-24

### Fixed

- **No sound after switching Settings → Audio Output to "Bit-perfect via Android" or "Standard Android Output":** switching out of "Bit-perfect (USB driver)" while playing left the new system `AudioTrack` opening into a DAC that was still claimed. Two causes are fixed:
  - The old player kept playing through the whole hand-back wait; its `UsbAudioSink` could re-claim the DAC on the next buffer (after an idle release), or its `BitPerfectAudioSink` delegate — no longer blocked once driver ownership flipped to false — could open its own direct track / set `BIT_PERFECT` mixer attributes. The switch now stops the old player *first*, snapshots the queue/position/play-intent beforehand, and reads ownership *before* `stop()` so the soft-replug is always waited out. The rebuilt player resumes from the snapshot instead of from a post-stop timeline placeholder.
  - On SoCs where the `USBDEVFS_RESET` soft-replug re-enumerates the device but never re-binds the kernel `snd-usb-audio` driver, the system modes stayed silent until a physical replug. The sysfs unbind/bind fallback (`forceKernelRebind`, needs root; best-effort via `su`) is wired back into `resetUsbDevice()`, and the switch waits a settle beat after the rebind before rebuilding (matching the exit path).

- **Seeking a SACD ISO re-decoded the track from the start:** `SacdProgressiveMediaExtractor.init()` re-created the extractor on every load (seek that missed the buffer, period reset, retry), so each seek hit a fresh, unopened native reader and the seek was dropped. The extractor is now kept across loads, like `BundledExtractorsAdapter`, and seeks apply to the already-open reader.

- **Transient SMB read errors truncated SACD/DSD tracks:** read/decode failures were raised as `ParserException`, which media3 never retries, so a dropped TCP session skipped the rest of the track. They are now `IOException`s, which media3's load-error policy retries; the native reader re-reads the same sectors, a failed native seek is re-applied from the next read, and the SMB file handle is reopened once on a dropped connection.

- **content:// DSF/DFF files without a file name in the URI were not detected:** the extension check missed MediaStore ids and some document providers, sending DSD files to the default extractors. The provider's `DISPLAY_NAME` is now consulted for `content://` URIs.

- **Native FLAC engine races (USB driver mode):** the pending-seek target and flag pair could drop a seek requested while another was being carried, and the target was read/written unsynchronized; it is now a single atomic exchanged value. `NativeAudioEngine` is `@Synchronized`, so position reads or `setNextFd` racing `destroy()` can no longer dereference freed native memory. A fresh engine is started silently and resumed after the first seek, removing an audible blip at the start of a track on resume.

- **24-bit-in-32-bit USB DACs received the wrong container size:** the alt-setting parser reported the declared *resolution* instead of the *container* size (`bSubslotSize`), so a DAC expecting 32-bit containers was fed 3-byte samples (noise). It now derives the container width from `bSubslotSize`.

- **USB feedback misparsed for non-Q16.16 formats:** some DACs report feedback in another scale (10.14 in 3 bytes, or per-ms frames); the raw value was always divided by 65536. The power-of-two scale is now detected once from the first plausible reading, like Linux `snd-usb-audio`.

- **Audio thread busy-polling / per-URB allocations:** the USB reap loop polled every 125 µs (~8000 wake-ups/s at nice -19); it now sleeps in `poll()` until a URB completes. The residual-merge buffer is reused instead of `malloc`/`free` per submit, and `AsyncBufferedDataSource`'s I/O thread sleeps on a condition variable instead of waking every 5 ms when the buffer is full or at EOF.

- **DoP stream failure left DSD silent or reaching a speaker as noise:** a DoP stream the USB driver cannot open at `dsd_rate/16` (or that it drops mid-stream) now falls back to PCM for that track instead of failing outright, and re-evaluates on the next track. A new DAC or a changed DSD Output setting clears the fallback.

### Changed

- **Menu/icon refresh:** new vector icons for every settings card and dialog option (including DSD, LAN control, network buffer, screensaver, scan), a new launcher icon and banner, and a smaller `app_banner.png`.
- **DSD Output label:** "Convert to PCM" now reads "176.4 / 192 kHz" to reflect the output rate family.

### Removed

- **Settings → Stay Awake While Playing:** the keep-awake behaviour itself is unchanged (still handled automatically during playback), but the explanatory settings card was removed.

## 3.1.0-beta3 - 2026-09-23

### Fixed

- **NVIDIA Shield / Android TV still went to sleep during playback (3.1.0-beta2's fix was incomplete):** on Android TV, "screen off" *is* standby, and there are two independent standby timers. 3.1.0-beta2 switched the playback wake lock from `SCREEN_DIM_WAKE_LOCK` to `PARTIAL_WAKE_LOCK`, which keeps the CPU running but is not counted by `PowerManager` as keeping the device awake — so the normal inactivity timeout (`screen_off_timeout` → system screensaver → `sleep_timeout` "Put device to sleep") could fire again mid-listening, and the inattentive-sleep timer (`attentive_timeout`) was never blockable by any wake lock in the first place. Both are now handled while music is playing:
  - **Normal inactivity timeout:** the visible activity sets `FLAG_KEEP_SCREEN_ON` while `PlaybackService` reports active playback (new `PlaybackService.keepAwake` state mirrored by `BaseActivity`). The app's own screensaver still blanks the panel, so there is no extra burn-in risk; with the player in the background the system timers apply as before.
  - **Inattentive-sleep timer (`attentive_timeout`):** ignores every wake lock and window flag by design. If the user grants `WRITE_SECURE_SETTINGS` once over adb, the service sets it to "never" while playing and puts the user's value back 30 s after playback stops, on Exit/service teardown, and — if the app died while overriding it — on the next service start or boot. A value changed from Android TV settings in the meantime is left alone.
    ```
    adb shell pm grant com.github.antoxa78.bitperfectplayer android.permission.WRITE_SECURE_SETTINGS
    ```

- **Memory corruption and dropped audio at 705.6/768 kHz in "Bit-perfect (USB driver)" mode:** each URB carries 8 microframes of audio, which for 32-bit stereo at 705.6/768 kHz is ~5.6–6.2 KB, but the ring-slot buffers (`USB_AUDIO_URB_BUFFER_SIZE`, also the residual buffer) were sized for 384 kHz at most (4096 bytes). Every URB at those rates was `memcpy`'d past the end of its heap buffer, and leftover data too large for the residual buffer was silently dropped. The buffers are now 8192 bytes (32-bit stereo up to ~1 MHz); a stream whose worst-case URB (nominal rate +1% feedback headroom) still would not fit is refused at creation so playback falls back to system audio instead of corrupting memory, and `submitPcmToUrbs()` refuses to copy an oversized URB as a last line of defence. The initial feedback reading at stream start now gets the same ±1% sanity check as the continuous readings, so a bogus first value can no longer size packets.

- **Gaps between tracks with the native FLAC engine ("Bit-perfect (USB driver)" mode, local FLAC):** at the end of a file the engine's decode thread exited, the 80 ms USB ring drained, and the player then had to seek to the next item, reopen the file and wait for its first buffer before a new engine started — an audible gap (and a DAC underrun) at every track change, breaking gapless albums. The engine is now handed the next local FLAC in advance (`NativeAudioEngine.setNextFd`); a background thread opens and parses it, and at end of stream the decode thread swaps it in and keeps feeding the *same* USB stream, so consecutive tracks are output back to back without a single missing sample (host-tested bit-exact across 16→16, 16→24-bit and three-track chains, and under ThreadSanitizer). The player is then moved to that item purely for its timeline; `UsbAudioSink` ignores the seek-induced `pause()`/`flush()` so the engine is never stopped. The next item follows shuffle and repeat-all, repeat-one loops the same file gaplessly, queue edits re-queue, and a next track with a different sample rate or channel count still ends normally and reconfigures the DAC as before. The non-gapless fallback now also honours repeat-one (it used to skip to the next item).
- **Audio threads ran at normal priority:** the native decode thread — the only thread feeding the USB ring — requested `SCHED_FIFO`, which Android never grants to apps; the failure was ignored, so it ran at default priority. It now raises itself to nice -19 (Android's urgent-audio level, which apps are allowed), as does `UsbStreamingThread` (previously Java `MAX_PRIORITY`, i.e. nice -8). The ExoPlayer→USB path also reuses its PCM arrays instead of allocating one per buffer, removing a steady stream of garbage from the audio path. Fewer dropouts under load (SMB, UI work).
- **"Bit-perfect via Android" never used the Android 14+ bit-perfect mixer for FLAC/ALAC/MP3/AAC:** because the sink advertises float (so 24-bit sources aren't truncated), Media3 asks decoders for float output, but USB `MIXER_BEHAVIOR_BIT_PERFECT` mixers exist only for the DAC's integer formats — the float track never matched one (`No matching BIT_PERFECT mixer found … encoding=4`) and fell back to the resampling system mixer. `BitPerfectAudioSink` now opens the track as int32 (else int24) when such a mixer exists and converts float→int exactly (bit-exact for any ≤24-bit source). No change below Android 14 (the Shield's Android 11 has no 24/32-bit `AudioTrack`).
- **Undefined behaviour in the 16/24→32-bit padding (USB driver):** `padInt16ToInt32`/`padInt24ToInt32`/`shiftInt32From24` left-shifted negative signed samples, which is undefined in C++ before C++20. Now shifted as unsigned — the same bits, without relying on the compiler.
- **Native engine thread leak:** a decode thread that ended by itself at end of file was never joined, leaking its stack each track.

### Added

- **DoP (DSD over PCM) output — Settings → DSD Output:** with "DoP" selected, SACD ISOs, DSF and DFF are sent to the DAC as DoP instead of being converted to PCM in the app, so a DoP-capable DAC (e.g. the DR70) decodes native DSD itself — no in-app filtering at all. The DSD bits are packed 16 per 24-bit sample under the alternating 0x05/0xFA markers at dsd_rate/16 (176.4 kHz for DSD64, up to DSD256 at 705.6 kHz), verified bit-exact on the host. DoP is only used in "Bit-perfect (USB driver)" mode with a USB DAC attached — the one path that delivers the samples untouched; otherwise (and by default) DSD is converted to PCM. The choice is made when each track starts loading. Now Playing shows "DSD64 DoP" / "DSD64 → PCM".
- **DSF and DFF (DSDIFF) playback** — local, content:// and SMB, DSD64 to DSD512, mono/stereo, with seeking. In PCM mode a new native converter uses FFmpeg's dsd2pcm followed by an anti-alias filter designed for each DSD rate (the SACD path's naive sample-dropping for ratios above 2:1 is not used): a tone that would alias into the audio band is suppressed by 100 dB (DSD64), 125 dB (DSD128) and 145 dB (DSD256). DST-compressed DFF and multichannel files are rejected with a clear error.
- **Settings → Stay Awake While Playing:** shows whether the inattentive-sleep timer is handled (permission granted, or the device timer is already "Never") and, if not, the one-time adb command to enable it.

## 3.1.0-beta2 - 2026-09-22

### Fixed

- **Android TV / NVIDIA Shield no longer falls asleep during music playback:** the Shield's standby often came from the Android TV *attentive-sleep* timer (`Settings.Secure.attentive_timeout`, default 5 minutes on many boxes), which puts the TV to sleep after that long with no remote input — even while audio is actively playing with the screen on. That sleep cuts USB power, drops the DAC, and interrupts the stream. The app now holds a `PARTIAL_WAKE_LOCK` for the duration of playback (keeping the CPU from suspending while letting the screen time out normally), and documents that wake locks alone **cannot** suppress the TV-standby timer — the device must also set the sleep timers to never:
  ```
  adb shell settings put secure attentive_timeout 2147483647
  adb shell settings put secure sleep_timeout 2147483647
  ```
- **Android / standard audio output went silent after using the USB-driver mode (regression):** the previous build dropped the `USBDEVFS_RESET` from the driver's DAC-release path (believing it caused disconnects), which left the kernel's `snd-usb-audio` driver un-rebound — so switching out of "Bit-perfect (USB driver)" produced no sound. The reset is restored in `resetUsbDevice()`; the disconnect events it had been blamed for were actually HDMI-CEC/TV power-down cutting power to the whole USB port, not this per-device port reset. The sysfs unbind/bind fallback is no longer needed on the release path.

### Notes

- **Debug help for DAC front-display issues:** `adb shell setprop debug.decent.nofeedback 1` disables the continuous async-feedback polling (keeping the one-shot initial calibration read), for isolating clock-adaptation and display-update interactions with the DAC.

## 3.1.0-beta1 - 2026-09-10

### Added

- **"Standard Android Output" audio output mode:** a third option in Settings → Audio Output alongside "Bit-perfect via Android" and "Bit-perfect (USB driver)". Uses the plain system audio pipeline — the normal Android mixer, normal resampling/volume ducking — with no direct/bit-perfect `AudioTrack` and no bit-perfect mixer-attribute negotiation. Useful when bit-perfect output isn't wanted or isn't working on a given device/DAC.

### Fixed

- **Wrong cover art shown on multi-disc releases:** `NowPlayingActivity.loadAlbumArt()`'s dedup/cache key was `artist|album` (falling back to the track title) only, with no reference to which folder the track actually came from. A box set split into per-disc folders (or any duplicate rip of an album kept in two places) has the same artist/album tags on every disc, so once art was fetched or matched for the first disc, every later disc's tracks matched the same cache key and kept showing that first disc's cover — including a wrong online (MusicBrainz/iTunes) match getting "stuck" across discs. The key now also folds in the track's source folder (`folderKeyFor()`), so each disc/folder is looked up independently while same-folder track changes still skip the redundant network lookup as before.

## 3.0.7-beta1 - 2026-09-08

### Fixed

- **Kernel rebind of the USB-audio driver on Exit could be skipped on some hardware:** `resetUsbDevice()` relied on `USBDEVFS_RESET` alone to re-probe `snd-usb-audio` when handing the DAC back to the system. On a Mi TV box (Android 14) the reset re-enumerates the device at the bus level (Android reports the audio device "added"), but the ALSA card never reappeared — every other app stayed silent until a physical unplug/replug. The driver now also issues `USBDEVFS_CONNECT` on each audio interface after the reset (the exact inverse of the `DISCONNECT` its force-claim issued), which asks the kernel to run its own driver matching instead of relying on the reset side-effect.
- **Sysfs unbind/bind hand-back fallback now works under root:** when the framework still cannot re-arm the vendor HAL (its USB output only recovers on a real host-level detach, which no usbfs call produces), `forceKernelRebind()` performs a genuine sysfs unbind/bind of the USB device. It now also escalates via `su` when the default SELinux policy blocks app-level `/sys/bus/usb` access, so a rooted box can hand the DAC back automatically where a locked one cannot.
- **Exit no longer kills the process mid-release:** the post-exit USB-rebind wait used to trust the USB audio device "added" callback immediately, which can fire while `releaseUsbStream()` is still dropping its interface claims — letting Exit kill the process before the hand-back finished and leaving every other app silent. The release is now always waited out first (bounded by `USB_REBIND_MAX_WAIT_MS`), with the watcher honored only once the release has actually completed.

### Notes

- This is a **beta** of the ongoing "hand the USB DAC back to other apps after Exit" work. Diagnosis confirmed the framework can be handed back correctly, but on non-rooted boxes the vendor USB HAL still requires a real host-level disconnect (a physical replug) before other apps get sound, as described in 3.0.4.

## 3.0.6 - 2026-09-07

### Fixed

- **DAC stays locked on the last played stream rate after Exit:** the usbdevfs release only stopped the stream, drained the in-flight URBs, and soft-replugged (`USBDEVFS_RESET`) so the kernel could rebind its USB-audio driver. But a UAC2 Clock Source's rate is a control value retained in the DAC's firmware — a USB reset re-enumerates the device without power-cycling it, so the last `SET_CUR` (the final track's rate) survived the hand-back and the DAC kept clocking/displaying it until physically unplugged. `releaseUsbForIdle()` now restores the DAC's default idle rate first: it selects alt-setting 0 (zero-bandwidth, freeing the ISO ring) and issues `SET_CUR` to the lowest rate advertised in the device's AS Format Type I descriptors (44.1 kHz fallback) before the soft-replug. This also covers the Settings → Audio Output switch, screen-off/pause, and the LAN-control exit path, all of which hand the DAC back through the same release.

## 3.0.5 - 2026-09-07

### Fixed

- **16-bit PCM never got the Android 14+ bit-perfect mixer:** `BitPerfectAudioSink.isDirectCandidate()` only matched `ENCODING_PCM_24BIT`/`_32BIT`/`_FLOAT`, so a plain 16-bit FLAC/WAV (ordinary CD-quality rips — the most common case) fell through to the delegate's regular `AudioTrack` in "Bit-perfect via Android" mode. That path never calls `BitPerfectManager.updateAudioTrack()`, so `MIXER_BEHAVIOR_BIT_PERFECT` was never requested for 16-bit tracks, leaving the system mixer free to silently resample them (e.g. 44.1kHz → 48kHz) to its internal rate. `isDirectCandidate()` now also matches `ENCODING_PCM_16BIT`, so 16-bit content gets the same direct-`AudioTrack` + bit-perfect-mixer negotiation as 24/32-bit content.
- **Float→int conversion truncated instead of rounding:** `convertFloatToInt16/24/32()` in `usb-audio-output.cpp` (the path used for ExoPlayer-decoded, non-native-FLAC playback through the USB driver) cast the scaled float straight to an integer, which truncates toward zero — a consistent up-to-1-LSB downward bias on every sample. The round-trip is normally exact for on-spec input, but any upstream gain/mixing/resampling that isn't itself power-of-two-exact turns that bias real. Now rounds to nearest (`roundf`/`round`) before clamping and casting.
- **Gapless transition into a different sample rate could stall the main thread:** `UsbAudioSink.configureUsbBitPerfect()` does blocking native ioctls plus a flat 50ms sleep for DAC PLL lock. When the native FLAC engine finished a track and a deferred cross-rate reconfiguration was pending, `cleanupFinishedEngine()` ran that call inline from `onMediaItemTransition()` — the player's application-thread callback, which is the main thread here since `ExoPlayer.Builder` is never given a custom `Looper`. A gapless transition into a track with a different sample rate/channel count therefore briefly stalled the main thread on every such transition. The deferred call now runs on a background thread; `configureUsbBitPerfect()` is guarded by a new `configureLock` so a concurrent call from `configure()` (ExoPlayer's renderer thread, for the same transition) waits for it instead of racing it on the same USB device/fd.

### Removed

- **Dead debug-log readers:** `PlaybackService.readDebugLog()` and `clearDebugLog()` had no remaining callers now that the Settings → Debug Log screen was removed in 3.0.4 — `appendDebugLog()` (still used by the exit/DAC-release path) and its supporting `debugLogDir`/`DEBUG_LOG_FILE`/`debugLogLock` are unaffected.

## 3.0.4 - 2026-09-06

### Fixed

- **Still no sound in other apps after Exit on some devices (root cause):** `UsbAudioDevice.resetUsbDevice()` — the function that hands the DAC back to the system — issued `USBDEVFS_RESET` *before* releasing this app's force-claimed interfaces, with the actual release happening only afterward. While an interface is still claimed via usbfs there is no kernel driver attached to it for the reset's rebind cycle to act on, so the kernel simply preserved the app's own claim straight through the reset; releasing a moment later did not itself trigger a fresh driver probe. The DAC was therefore never genuinely handed back on any Exit, even though the process had already terminated — only a real physical unplug/replug (a from-scratch enumeration) actually restored other apps' sound. `resetUsbDevice()` now releases the streaming and control interfaces first, then resets, then closes the connection.
- **USB rebind detection could falsely report success or exhaust its entire wait doing nothing:** on devices where `/dev/snd` cannot be listed at all (e.g. SELinux-restricted), the post-exit rebind wait had no way to detect the DAC coming back and either gave up after a blind fixed grace or, worse, could spend its whole 10s budget stuck waiting on the driver's internal "release in flight" flag before ever checking for the device — leaving zero time to actually observe the rebind. Detection now falls back to `AudioDeviceCallback.onAudioDevicesAdded` on those devices, registered up front and raced against every wait phase (not only consulted afterward), and a short settle delay is added once a rebind is observed before the process actually exits, matching how the app already treats that same event elsewhere (`USB_SETTLE_MS`) rather than acting on it instantly.

### Removed

- **Settings → Debug Log:** the on-device, adb-free log viewer added while diagnosing the above (needed because wireless debugging disables the USB port entirely on some Android TV boxes, making logcat unavailable with the DAC connected). No longer needed now that the underlying bug is fixed.

## 3.0.3 - 2026-09-05

### Fixed

- **Still no sound in other apps after Exit (3.0.1's fix was insufficient):** `prepareForProcessExit()` requested the DAC release but only waited a fixed 300ms before calling `System.exit(0)`. `releaseUsbForIdle()` merely kicks off a USBDEVFS_RESET soft-replug on a background thread — the kernel can take several seconds to re-probe and re-register the USB sound card afterward (the same window `applyOutputModeAudioReset()` already blocks on for the Settings → Audio Output switch). 300ms was nowhere near enough, so the process was still usually killed mid-reset. `prepareForProcessExit()` now takes a completion callback and does the same bounded wait-for-rebind (`waitForUsbRebind`, capped at 10s) on a background thread; both Exit handlers in `MainFragment.kt` (back-button confirmation and Settings menu) now call `System.exit(0)` from that callback instead of after a fixed delay. Exit can take noticeably longer in the worst case (up to ~10s) since it now genuinely waits for the kernel hand-back, but the app UI closes immediately either way.
- **USB DAC unplugged mid-stream could leave a stale exclusive claim:** `onAudioDevicesRemoved` (fired when the system notices the USB audio device disappear) only called `bitPerfectManager.clear()`, unlike every other DAC-losing path (pause, idle/ended, screen off/on, onDestroy, exit) which also calls `releaseUsbDriverDac()`. The vendored usbdevfs driver has no disconnect detection of its own, so a physical unplug while it owned the DAC could leave `usbDriverOwnsDac` stale. Now calls `releaseUsbDriverDac()` too.

## 3.0.2 - 2026-09-05

### Fixed

- **Tunneling could silently rebuild a non-tunneled direct AudioTrack:** `BitPerfectAudioSink.enableTunnelingV21()` released the active direct track but left `directMode` set, so a `handleBuffer()` call arriving before the next `configure()` would re-create a plain direct `AudioTrack` from the stale format instead of routing to the (tunneled) delegate — contradicting `isDirectCandidate()`'s own tunneling check. `directMode`/`directFormat` are now cleared in the same step as the track.
- **A dead `AudioTrack` could crash mid-teardown:** `releaseDirectTrack()` guarded `track.pause()` against exceptions but called `track.release()` unguarded; a track already in a bad state (e.g. dead object after the DAC drops mid-stream) could throw out of `reset()`/`configure()`/`setAudioAttributes()`/tunneling changes on ExoPlayer's playback thread. `release()` is now wrapped the same way as `pause()`.

## 3.0.1 - 2026-09-05

### Fixed

- **No sound in other apps after exiting the player:** `PlaybackService.onDestroy()` cleared the Android bit-perfect mixer preference but never released the usbdevfs driver's exclusive USB claim on the DAC, so exiting while that mode (the default) was streaming left the DAC unusable for every other app. Worse, both Exit actions (back-button confirmation and the Settings menu) called `System.exit(0)` on the same tick as `stopService()`, which almost always won the race against the service's own (async) teardown and the driver's background release thread. `onDestroy()` now also calls `releaseUsbDriverDac()`, and the Exit handlers request the release synchronously via a new `PlaybackService.prepareForProcessExit()` and give it a short grace period before killing the process.

## 3.0.0 - 2026-09-05

### Added

- **Bit-perfect (USB driver) output mode:** a userspace USB Audio 2.0 driver (vendored from decent-player, `third_party/decent-player/libs/`) now streams PCM directly to the DAC over usbdevfs, bypassing the entire Android audio stack. Local FLAC files are decoded by a native engine writing straight to the USB isochronous endpoint; all other formats use the ExoPlayer pipeline through the driver. The driver claims the DAC only while actively streaming and soft-replugs (USBDEVFS_RESET) on release, so other apps and the system HAL can use the DAC whenever playback is idle.
- **Settings → Audio Output:** new settings card to switch between "Bit-perfect via Android" (direct AudioTrack at the DAC's native rate through the system media stack) and "Bit-perfect (USB driver)". Switching at runtime releases the previous mode's DAC claim, waits for the USB sound card to re-register after the soft-replug, and rebuilds ExoPlayer in the new mode with the queue, position and play-state restored.
- **USB attach handling:** the app now matches USB audio-class devices (`USB_DEVICE_ATTACHED` intent filter + `usb.host` feature), and the service requests USB permission up front so playback does not silently fall back to the AudioTrack path on the first track. A bounded startup probe retries while the DAC is mid-re-enumeration.
- **Instant USB DAC recovery on wake:** the DAC's USB link is torn down during suspend and re-enumerates on wake — slowly and unreliably. The service now registers an `AudioDeviceCallback` and re-negotiates the audio sink the instant the DAC's audio side re-registers (the earliest moment a fresh bit-perfect session can open), instead of relying only on the single-shot wake check that can miss the re-link window.

### Fixed

- **Audio Output switch could stall for up to 60 s:** the wait for the DAC's USB sound card to re-register after the soft-replug keyed on a *new* `controlC` name — but the card usually re-registers under the same index, and `/dev/snd` may not be listable at all, so the switch could hang for the full budget with silence. Detection now watches for the card to unbind and rebind (any index), the budget is bounded at 10 s with a short fixed grace when `/dev/snd` is unobservable, and the player rebuild always proceeds afterwards.
- **Audio Output switch waited when nothing was released:** if the usbdevfs driver did not own the DAC (paused/idle), no USB reset was triggered, yet the switch still waited for a re-enumeration that could never happen. The release now reports whether it actually fired, and the rebuild is immediate when it did not.
- **Re-selecting the active Audio Output mode tore the DAC down for nothing:** the dialog now no-ops when the selected mode equals the effective current mode (including the migrated legacy setting).
- **Settings subtitle could disagree with the service:** the "Audio Output" card now applies the same legacy-`usbdevfs_driver` migration and removed-mode mapping as the service, so the displayed mode always matches actual playback.
- **No other app can play audio after the Shield wakes from sleep (USB DAC):** on Android 11 the `usb_audio` HAL is direct-only — while the player's AudioTrack is attached, the DAC's output is pinned to the track's sample rate and every other app's 48 kHz stream fails with `EINVAL` (silence everywhere else). Media3 keeps the track attached on pause and the framework's dead-object auto-restore re-attaches it, so the lock outlived pause and sleep/wake. The track is now released whenever playback is not actively running: on pause, on screen-off, and on wake — the DAC returns to the default mix rate and other apps play again immediately. Resume re-negotiates a fresh bit-perfect stream (`play()` re-prepares from `STATE_IDLE`; the MPD server reports the released state as "pause", not "stop").
- **Android 14+ stale bit-perfect mixer preference after sleep:** the uid-scoped `setPreferredMixerAttributes` preference survives suspend in AudioService; it is now cleared on `ACTION_SCREEN_ON`, and the sink is re-negotiated when playback is still active.

### Changed

- The legacy "usbdevfs driver" boolean setting is migrated to the new `audio_output_mode` preference on first read; the removed "Default (Android audio)" mode maps to "Bit-perfect via Android".
- media3 is pinned to 1.5.1 across all configurations (the vendored driver wrapper builds against the same version).

## 2.9.1 - 2026-09-02

### Fixed

- **Install on 32-bit Android TV:** release APK now includes native libs for all ABIs (armeabi-v7a, arm64-v8a, x86, x86_64), fixing `INSTALL_FAILED_NO_MATCHING_ABIS` on 32-bit devices like Xiaomi Mi TV.
- **Stream startup delay:** reduced minimum buffer from 60s to 5s — radio streams now start in ~5 seconds instead of ~60.
- **Radio stream buffering:** increased playback back-buffer from 2.5s to 5s, giving more headroom to absorb network jitter during peak hours.

## 2.9.0 - 2026-08-30

### Added

- **SACD ISO playback (DSD/DST → PCM):** Super Audio CD images (`.iso`) play natively over SMB or local storage. A native decoder (sacd-ripper libsacd + FFmpeg dsd2pcm) converts DSD/DST to float32 PCM at 176.4 kHz and feeds it through the existing bit-perfect `AudioTrack` chain. Stereo tracks are listed as individual items with correct titles, artists, and durations.
- **SACD ISO support in the MPD server:** ISOs now appear in `lsinfo`/`listall` and expand into their tracks when added/played from a remote client (MALP etc.).
- **MediaSession playback resumption:** the persisted queue/index/position is restored when the system resumes playback after the process is killed.

### Fixed

- **Startup crash:** registering the BouncyCastle security provider before OkHttp's TLS setup could race `SSLContext.init` ("BKS not found"); the SMB context is now pre-warmed after the HTTP client is built.
- **Playback reliability for SACD:** transient SMB errors no longer truncate a track (decode errors now retry instead of ending the stream), the extractor's native decoder no longer leaks on seeks, and the per-track SMB connection is closed on release.
- **Decode throughput:** the DSD→PCM decimation FIR is NEON-vectorized and the two channels decode in parallel, raising throughput from ~0.7× to ~1.7× realtime so playback no longer drains its buffer and stutters.

## 2.8.5 - 2026-08-29

### Added

- **SMB network share browsing over MPD:** Configured Samba shares are now exposed as virtual `smb://` roots in `lsinfo`, so remote MPD clients can browse them. `smb://` URIs (files or directories) expand into playable media items with embedded credentials — the player streams directly from the share via jcifs-ng; no files are transferred.
- **Folder album-art for `smb://` tracks** in MPD `albumart` responses.

### Fixed

- **MPD client connection drops on unroutable SMB hosts:** Jcifs exceptions (e.g. "network name cannot be found") are now converted into proper MPD ACK errors instead of closing the client socket.
- **Stray exceptions in the MPD command loop** now return `ACK 56` instead of terminating the connection.

### Improved

- `smb://` directory URIs are normalized with a trailing slash so jcifs-ng child paths keep the full share prefix (`smb://host/share/child`).

## 2.8.3 - 2026-08-26

### Fixed

- **SMB data source thread safety:** Added synchronization to all SmbDataSource methods to prevent race conditions when ExoPlayer accesses the data source from multiple threads.
- **MPD queue version race condition:** `scheduleVersionBump()` now increments the pending bump token inside the queue lock to prevent two threads from obtaining the same token.
- **MPD nullable Boolean crash:** `binaryResponseSent.get()` (a nullable `ThreadLocal<Boolean>`) is now compared with `!= true` instead of using the `!` operator, preventing potential `NullPointerException`.
- **Null-safe URI authority access:** `DocumentsContract.buildTreeDocumentUri()` calls no longer use `!!` on `uri.authority`, preventing crashes on malformed URIs.
- **Playlist parser null safety:** M3U, PLS, and CUE parser loops no longer use `line!!`, safely handling null reads.
- **Browse adapter null safety:** `getItem()!!` in list adapters replaced with null-safe returns to prevent crashes on invalid positions.
- **SMB file resource cleanup:** `SmbDataSource.close()` now nulls the `SmbFile` reference alongside `SmbRandomAccessFile` to ensure full resource release.

### Improved

- **Removed redundant `@Volatile`** on `PlaybackService.activeMediaId` which is already protected by `icyInfoLock`.

## 2.8.2 - 2026-08-24

### Fixed

- **MPD playlist flashing empty in MALP:** Bursts of queue edits triggered one `changed` event each, so MALP cleared and refetched the playlist repeatedly. Version changes are now settled/coalesced into a single bump, and the queue version survives restarts so clients don't refetch an unchanged playlist.
- **MPD command during idle racing the event write:** A command arriving while `idle` was pending could emit `changed:` on top of the command's own response, causing "connection reset" + playlist refetch cycles in MALP. The pending idle event is now consumed and dispatched instead.
- **MPD empty playlist right after a process restart:** The saved queue is now restored at service start, so LAN clients never see a briefly-empty playlist.
- **M3U titles polluted with `tvg-*` attributes:** Title extraction now uses the last comma (attributes sit between the duration and the title).
- **Stored-playlist rename command:** Fixed a stray whitespace that produced `unknown command` for `rename`.

### Added

- **Album art over MPD:** `albumart` command, with online cover lookup for live streams in search results.
- **Live track metadata on system surfaces:** ICY stream info is now pushed to the MediaSession, so the Shield home Now Playing bar and other controllers show the real track/artist instead of "Bitperfect Player - Unknown".

### Improved

- **Shared track info resolution:** Extracted into `TrackInfoResolver` so the Now Playing screen and the main-screen card always show identical title/artist/album (including ICY streams, fallbacks, and "Artist - Title" splitting), with duplicate artist/album rows removed.

## 2.7.1 - 2026-08-18

### Fixed

- **Resume playback for radio stations:** Live streams (duration unknown) previously persisted an unbounded playback position. Restoring it made ExoPlayer seek past the stream end on seekable radio streams (e.g. MP3 with Xing/VBR headers), instantly ending playback instead of resuming the last station. Live streams now always save/restore position 0, including the Exit path and USB DAC sink resets.
- **Auto-resume after a radio error:** If a station errored and the reconnect loop left the player idle with items queued, relaunching the app no longer leaves it dead — it gets a fresh prepare+play.
- **Radio stations not resuming with a USB DAC:** The 1.5s startup DAC reset raced with auto-resume. A stream still buffering reported `isPlaying == false`, so the reset's restore step never called `play()` and the station stayed paused forever. The sink reset now captures and restores `playWhenReady` (play intent) instead of `isPlaying`.

## 2.7.0 - 2026-08-17

### Fixed

- **Memory leaks and crashes:** Player listener in MainFragment and NowPlayingActivity now properly removed on view/activity destroy.
- **Screensaver handler leak in BaseActivity:** Bounce animation handler promoted to class field; `onDestroy()` cancels all callbacks and hides the screensaver.
- **Fragment detachment crash:** `requireContext()` in background-thread `runOnUiThread` blocks now guarded with `isAdded` check (3 call sites).
- **OkHttp response body leak in NowPlayingActivity:** Non-2xx art responses now closed via `.use {}` to prevent connection pool exhaustion.
- **Multiple progress-update loops in NowPlayingActivity:** Each `startProgressUpdate()` call now cancels any previous runnable before starting a new one.
- **Double-seek on D-pad in Now Playing:** `seekTo` removed from `onProgressChanged`; seeking now only occurs on `onStopTrackingTouch`.
- **Invisible control buttons:** Default tint in `updateControlButtonsTint` changed from `Color.TRANSPARENT` to theme colour.
- **Resume playback toggle default mismatch:** `toggleResumePlayback()` now reads pref with default `true`, matching `isResumeEnabled()`.
- **Position lost on Exit:** Exit action now calls `saveCurrentPositionSync()` (commit) before `System.exit(0)` instead of relying on async `apply()`.
- **Playlist scan thread race:** Stale background scan threads now discard results via a generation counter.
- **USB hotplug pileup:** `resetAudioSink()` restore step is now a cancellable field; rapid calls cancel the previous pending restore.
- **USB attach callback pileup:** `usbSettleRunnable` stored as field and cancelled before re-posting.
- **Resume playback now triggers correctly when entering while player is paused** (ready but not playing).

## 2.6.2 - 2026-08-14

### Added

- Android 14+ bit-perfect mixer negotiation for compatible USB audio devices.
- Direct high-resolution PCM output with Media3 fallback handling.
- USB DAC detection, reset controls, and output-device routing.
- Live ICY stream metadata in Now Playing and screensaver views.

### Improved

- Resume playback now restores the queue, URI, clipping range, position, and play state.
- Now Playing shows decoded sample rate and bit depth.
- Disabled audio offload and time-stretch processing for the bit-perfect playback path.
- Restricted external media-session access to this app and trusted controllers.

### Fixed

- Mixer cleanup races during USB disconnect and reconnect.
- Resume failures for CUE tracks and stale queue indexes.
- Media3 playback negotiation using a different USB device than the active audio track.
