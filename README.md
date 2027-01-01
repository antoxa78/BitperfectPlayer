# Bitperfect Player

[![Android CI](https://github.com/antoxa78/BitperfectPlayer/actions/workflows/android.yml/badge.svg)](https://github.com/antoxa78/BitperfectPlayer/actions/workflows/android.yml)
[![Latest release](https://img.shields.io/github/v/release/antoxa78/BitperfectPlayer?include_prereleases)](https://github.com/antoxa78/BitperfectPlayer/releases)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue.svg)](LICENSE)
[![Donate with PayPal](https://img.shields.io/badge/Donate-PayPal-00457C?style=for-the-badge&logo=paypal&logoColor=white)](https://www.paypal.me/antoxab1978)

A high-fidelity music player designed specifically for Nvidia Shield and other
Android TV devices, focusing on bit-perfect audio delivery and seamless
integration with both local and network storage.

## Support

Enjoying the app? A small donation is greatly appreciated and helps keep the project going:

<p align="center">
  <a href="https://www.paypal.me/antoxab1978" target="_blank">
    <img src="https://www.paypalobjects.com/en_US/i/btn/btn_donateCC_LG.gif" alt="Donate with PayPal" />
  </a>
</p>

## Screenshots

| Now Playing | Home |
| --- | --- |
| ![Now Playing](docs/screenshots/now-playing.png) | ![Home](docs/screenshots/home.png) |
| **Color Schemes** | **Screensaver** |
| ![Color scheme picker](docs/screenshots/themes.png) | ![Screensaver](docs/screenshots/screensaver.png) |

## Features

*   **Bit-Perfect Audio**: Bypasses system mixers where possible to ensure high-resolution audio reaches your DAC as intended — no resampling, no unwanted processing.
*   **SMB/Network Shares**: Stream your entire library directly from your PC, NAS, or server using SMB (jcifs-ng).
*   **DLNA Renderer (DMR)**: Cast audio from a phone, tablet or PC (BubbleUPnP, VLC, mconnect, Windows cast, ...) to the player over your local network. Discoverable via SSDP, with AVTransport, RenderingControl and ConnectionManager support. Toggle it under Settings → **DLNA Renderer**.
*   **Android TV Optimized**: A fully native Leanback interface designed for 1080p and 4K displays, controllable entirely by a standard TV remote.
*   **Internal File Explorer**: Robust file browsing that works even on Android TV 14, providing access to internal storage when system pickers are missing.
*   **Library Management**: Easily register local and network folders into a persistent "Local Music Library" on your home screen.
*   **Recursive Scanning**: Deeply scans folders for music files and `.m3u` / `.m3u8` playlists.
*   **Advanced Screensaver**: Features both a "Bouncing Text" mode and a "Pure Black" mode to prevent burn-in on OLED and Plasma screens.
*   **Smart Resume**: Remembers your entire queue, current track, and exact timestamp so you can pick up exactly where you left off.
*   **Detailed Metadata**: Displays bitrate, sample rate, bit depth, and full ID3 tag information (Artist, Album, Track).
*   **Remote Control**: A built-in MPD-protocol server with mDNS discovery — see [Remote Control](#remote-control) below.

## Supported formats

| Category | Formats |
| --- | --- |
| Lossless | FLAC, WAV, Monkey's Audio (`.ape` / `.mac`, including `.apl` link files), WavPack (`.wv`) |
| DSD / SACD | DSF, DFF, SACD ISO images |
| Lossy | MP3, M4A / AAC, OGG, Opus |
| Playlists & cue sheets | `.m3u`, `.m3u8`, `.cue` |

Whether playback is truly bit-perfect depends on your device, Android
version, output path and DAC. The Now Playing row shows the selected source
format. Long-press the DAC icon to open **Signal Path** and compare the source,
decoded format, Android track or USB stream, mixer status and readback.

## Audio output and recovery

*   **Bit-perfect Android**: a direct `AudioTrack` at the source rate, requesting
    a bit-perfect mixer on Android 14+. The panel reports whether that preference
    was accepted; it does not claim the mixer changed if it was unavailable.
*   **Bit-perfect (USB driver)**: the app's userspace USB Audio driver streams
    directly to the DAC, with automatic fallback to Android audio when needed.
*   **Strict bit-perfect (USB only)**: requires verified USB output. The DAC must
    report the requested sample rate, accept the channel count, and support the
    decoded PCM within its advertised integer resolution, or accept DoP. Float
    decoder output is accepted only when every sample maps exactly to that
    resolution. Missing verification, format changes and disconnects stop
    playback rather than falling back or converting. Some DACs do not implement
    sample-rate readback and therefore cannot pass Strict mode.
*   **Standard Android**: the normal Android audio pipeline and mixer.

USB slots and DAC resolution are reported separately: a 32-bit USB subslot may
carry only 24 valid bits. Clock confirmation comes from reading back the DAC's
sample-rate control during stream setup (not a continuous measurement). Android
`AudioTrack` configuration does not reveal the device's actual hardware rate, so
that value is shown as unknown rather than guessed.

Network playback over HTTP/HTTPS or SMB retries temporary failures after 2, 4,
8, 16 and 30 seconds, cancelling on Pause or Stop and restoring the budget after
30 seconds of stable playback. Authentication failures, missing files, other
TLS failures and permanent HTTP 4xx responses (except 408/429) are not retried.
Live streams restart at their default position; SMB retries refresh handles.

## Requirements

*   An Android TV device (Nvidia Shield is the primary target) running
    Android 9 or newer. The app requires Leanback, so it does not install on
    phones.
*   A 32-bit or 64-bit ARM CPU (`armeabi-v7a` / `arm64-v8a`).
*   Optional: a USB DAC for bit-perfect USB output.
*   Optional: an SMB share (PC, NAS or server) for network playback.

## Installation

1.  Download the latest APK from the [Releases](https://github.com/antoxa78/BitperfectPlayer/releases) page.
2.  Enable "Unknown Sources" (install via unknown apps) for your file manager on the Android TV device.
3.  Install the APK using the file manager.

## Usage

*   **Browsing**: Use the D-pad to navigate rows.
*   **Adding Music**: Go to "Actions" and choose "Internal Storage" or "Add SMB Source".
*   **Playlist Management**: While browsing, long-press a folder to "Add All" or "Replace" your current playlist.
*   **Now Playing**: Access the "Now Playing" row at the top to see high-res audio details and control playback. Long-press the DAC icon to open **Signal Path**; the **DAC details** button shows the connected USB device's capabilities.
*   **Exit**: Use the dedicated "Exit" button in the main menu to completely release audio resources and close the app.

## Remote Control

Bitperfect Player embeds an MPD-protocol server (default port `6600`, configurable in settings), so you can drive playback from another device on your network. The server advertises itself over mDNS (`_mpd._tcp`), so the companion app's **Scan network** action discovers it automatically; the advertisement can be turned off in Settings → **LAN Player Control** → **Discoverable via mDNS**. The companion **[Bitperfect Remote](https://github.com/antoxa78/Bitperfect-Remote)** app is a modern Android remote built with Kotlin and Jetpack Compose that connects to this built-in server (or to any standard MPD server) and gives you:

*   **Full Playback Control**: Play, pause, stop, next/previous, seek bar with real-time progress.
*   **Volume & Modes**: Volume slider plus repeat, single, shuffle, and consume toggles.
*   **Live Audio Info**: Real-time bitrate, sample rate, bit depth, and channel display.
*   **Music Browser**: Browse your library by folder and file, then add or play items directly.
*   **Queue Management**: View, reorder, clear, and manage the current playback queue.
*   **Album Art**: Built-in artwork fetching and display.
*   **Theming**: Dark / light / system themes with multiple accent colors.

Download the remote from its [Releases](https://github.com/antoxa78/Bitperfect-Remote/releases) page.

> **Security note:** the MPD server is reachable by other devices on your
> local network. Set a password in Settings → **LAN Player Control** if your
> network is shared with people or devices you do not trust, and never expose
> the MPD port to the internet. SMB and MPD passwords are stored encrypted
> with a key in the Android KeyStore.

## DLNA Renderer

Bitperfect Player includes a built-in UPnP/DLNA MediaRenderer (DMR), so it can
act as a cast target on your local network:

1. Keep the player running and DLNA enabled (Settings → **DLNA Renderer**,
   enabled by default, HTTP port `49494`).
2. In a DLNA controller on the same network — BubbleUPnP, VLC, mconnect,
   Windows' "Cast to Device", etc. — open the renderer list and select
   **Bitperfect Player (…)**.
3. Pick music in the controller and play it on the TV. Playback, pause, stop,
   seek and mute are controlled from the casting app; the player's queue
   switches to the cast track.

With the USB driver active, adjust listening volume on the DAC or amplifier.
DLNA volume accepts 0 (silence) and 100 (full level); intermediate levels
return a fixed-volume error. Android audio fallback retains digital volume control.

The renderer advertises itself via SSDP and serves AVTransport:1,
RenderingControl:1 and ConnectionManager:1. It accepts `http`/`https` audio
streams (FLAC, WAV, MP3, AAC, OGG/Opus, APE, WavPack, DSF/DFF — the same
formats the player decodes). It is a renderer only: browsing a DLNA media
server from the TV is not part of this feature.

Desktop-side casting tools live in the separate **Bitperfect-DLNA** project
(`Bitperfect-DLNA/`): a GTK tray app for MPRIS direct casting (original
files/streams), a file caster with Range seeking, a fooyin bridge and a
PulseAudio system-audio compatibility streamer. They target this renderer
and any other DLNA MediaRenderer on the same network.

> **Security note:** while enabled, any device on your LAN that can reach port
> `49494` can start, stop and control playback on the player. Disable
> **DLNA Renderer** in Settings if you do not want that on a shared network and
> never expose the port to the internet.

## Development

Built using Kotlin, AndroidX Media3 (ExoPlayer), and Leanback, with native
C/C++ decoders for APE and SACD/DSD.

### Building from source

You need JDK 17, the Android SDK (platform 36), the Android NDK and
CMake 3.22.1 or newer. Android Studio installs all of these; from the command
line:

```bash
git clone https://github.com/antoxa78/BitperfectPlayer.git
cd BitperfectPlayer
./gradlew :app:assembleDebug        # debug APK
./gradlew testDebugUnitTest         # JVM unit tests (app and vendored USB libraries)
./gradlew :app:lintDebug            # Android lint
```

The instrumented tests under `app/src/androidTest` need a real ARM Android TV
device — the APK ships ARM ABIs only, so an x86_64 emulator cannot install it.

Release builds are signed with credentials supplied through Gradle properties
(`RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`,
`RELEASE_KEY_PASSWORD`) kept outside the repository; debug builds need no
signing setup.

### Dependencies
*   `androidx.media3:media3-exoplayer`
*   `androidx.leanback:leanback`
*   `eu.agno3.jcifs:jcifs-ng`
*   Monkey's Audio SDK (MACLib) for `.ape` / `.mac` playback (BSD-3-Clause)

## Reporting bugs

Please open an [issue](https://github.com/antoxa78/BitperfectPlayer/issues)
and include:

*   Device model and Android version (e.g. Shield TV Pro, Android 11)
*   Bitperfect Player version (Settings → About)
*   DAC model and output mode, if the problem is audio-related
*   File format, sample rate and bit depth of the track that misbehaves
*   Where the music lives: internal storage, USB drive, SMB share or MPD remote
*   Steps to reproduce, and the debug log if you can capture one
    (Settings → Debug Log can share it over your LAN)

Audio problems are very device-specific, so the more of the above you can
provide, the faster they can be reproduced and fixed.

---

## License

BitperfectPlayer is licensed under the **GNU General Public License v3.0** (GPL-3.0). See [LICENSE](LICENSE) for the full text.

The app incorporates third-party code that requires copyleft licensing:

*   **sacd-ripper** (`libsacd`, `libcommon`, `libdstdec`) — GPL-2.0-or-later.
*   **FFmpeg** (`dsd.c`/`dsd.h`, `libavutil`) — LGPL-2.1-or-later.
*   **jcifs-ng** — LGPL-2.1 — SMB/CIFS networking.
*   **AndroidX Media3** and **OkHttp** — Apache-2.0.
*   **Bouncy Castle** — MIT.

Full attribution is in [NOTICE](NOTICE).
*Developed for audiophiles who want the best sound quality on their Stereo System.*
