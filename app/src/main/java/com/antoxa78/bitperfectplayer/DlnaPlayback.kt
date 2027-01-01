package com.antoxa78.bitperfectplayer

import android.os.Bundle
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player

/**
 * Identifies playback loaded by the embedded DLNA renderer.
 *
 * The marker lives in the MediaItem's [MediaMetadata] extras so every UI surface
 * (full-screen Now Playing, home card, screensaver) can tell a cast stream apart
 * from an ordinary HTTP radio stream without reaching into PlaybackService.
 * ResumeQueue does not persist extras, so a restored queue after a process
 * restart correctly loses the cast marker.
 */
object DlnaPlayback {
    /** User-facing message shown on UI surfaces while this item is active. */
    const val MESSAGE = "Playing via DLNA"

    /** Compact label for tight spaces such as the home Now Playing card subtitle. */
    const val SHORT_MESSAGE = "DLNA stream"

    private const val EXTRA_DLNA_STREAM = "com.antoxa78.bitperfectplayer.DLNA_STREAM"

    fun mark(builder: MediaMetadata.Builder): MediaMetadata.Builder =
        builder.setExtras(Bundle().apply { putBoolean(EXTRA_DLNA_STREAM, true) })

    fun isDlna(metadata: MediaMetadata?): Boolean =
        metadata?.extras?.getBoolean(EXTRA_DLNA_STREAM, false) == true

    fun isDlna(player: Player?): Boolean {
        val item = player?.currentMediaItem ?: return false
        return isDlna(item.mediaMetadata) || isDlna(player.mediaMetadata)
    }
}
