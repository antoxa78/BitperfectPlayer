# Bitperfect Player

[![Donate with PayPal](https://img.shields.io/badge/Donate-PayPal-00457C?style=for-the-badge&logo=paypal&logoColor=white)](https://www.paypal.me/antoxab1978)

A high-fidelity music player designed specifically for Nvidia Shield Android TV, focusing on bit-perfect audio delivery and seamless integration with both local and network storage.

## Support

Enjoying the app? A small donation is greatly appreciated and helps keep the project going:

<p align="center">
  <a href="https://www.paypal.me/antoxab1978" target="_blank">
    <img src="https://www.paypalobjects.com/en_US/i/btn/btn_donateCC_LG.gif" alt="Donate with PayPal" />
  </a>
</p>

## Features

*   **Bit-Perfect Audio**: Bypasses system mixers where possible to ensure high-resolution audio (FLAC, WAV, Monkey's Audio/APE, WavPack, DSD, etc.) reaches your DAC as intended.
*   **SMB/Network Shares**: Stream your entire library directly from your PC, NAS, or server using SMB (jcifs-ng).
*   **Android TV Optimized**: A fully native Leanback interface designed for 1080p and 4K displays, controllable entirely by a standard TV remote.
*   **Internal File Explorer**: Robust file browsing that works even on Android TV 14, providing access to internal storage when system pickers are missing.
*   **Library Management**: Easily register local and network folders into a persistent "Local Music Library" on your home screen.
*   **Recursive Scanning**: Deeply scans folders for music files and `.m3u` / `.m3u8` playlists.
*   **Advanced Screensaver**: Features both a "Bouncing Text" mode and a "Pure Black" mode to prevent burn-in on OLED and Plasma screens.
*   **Smart Resume**: Remembers your entire queue, current track, and exact timestamp so you can pick up exactly where you left off.
*   **Detailed Metadata**: Displays bitrate, sample rate, bit depth, and full ID3 tag information (Artist, Album, Track).

## Installation

1.  Download the latest release APK.
2.  Enable "Unknown Sources" on your Android TV device.
3.  Install the APK using a file manager.

## Usage

*   **Browsing**: Use the D-pad to navigate rows.
*   **Adding Music**: Go to "Actions" and choose "Internal Storage" or "Add SMB Source".
*   **Playlist Management**: While browsing, long-press a folder to "Add All" or "Replace" your current playlist.
*   **Now Playing**: Access the "Now Playing" row at the top to see high-res audio details and control playback.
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

## Development

Built using Kotlin, AndroidX Media3 (ExoPlayer), and Leanback.

### Dependencies
*   `androidx.media3:media3-exoplayer`
*   `androidx.leanback:leanback`
*   `eu.agno3.jcifs:jcifs-ng`
*   Monkey's Audio SDK (MACLib) for `.ape` / `.mac` playback (BSD-3-Clause)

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
