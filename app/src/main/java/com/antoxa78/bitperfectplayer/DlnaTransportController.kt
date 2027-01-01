package com.antoxa78.bitperfectplayer

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player

/**
 * State machine behind [DlnaTransport]. Owns DLNA metadata/next-track slots,
 * volume/mute state and the USB teardown grace period, while the host service
 * supplies player access and deferred-playback scheduling.
 */
internal class DlnaTransportController(
    private val host: Host,
    teardownGraceMs: Long,
    now: () -> Long = { SystemClock.elapsedRealtime() },
    private val itemFactory: (String, DlnaTrackMetadata) -> MediaItem = ::createDlnaMediaItem,
) : DlnaTransport {

    interface Host {
        fun <T> onMain(block: () -> T): T
        fun player(): Player?
        fun cancelPendingPlayback()
        fun cancelDeferredPlayback()
        fun scheduleDlnaPlay(delayMs: Long, action: () -> Unit)
        fun isWaitingForDlnaPlay(): Boolean
        fun hasActiveUsbOutput(player: Player): Boolean
        fun stopPlayer(caller: String)
        fun usbVolumeFixed(): Boolean
        fun applyGain(gain: Float)
    }

    val volume = DlnaVolume()
    private var metadataUri: String? = null
    private var metadataXml: String = ""
    private var metadataDurationMs: Long = 0L
    private var nextUri: String? = null
    private var nextMetadataXml: String = ""
    private var nextDurationMs: Long = 0L
    private var explicitStop = false
    private val usbTeardown = UsbTeardown(teardownGraceMs, now)

    override fun snapshot(): DlnaSnapshot = host.onMain { buildSnapshot() }

    override fun setUri(uri: String, metadataXml: String, metadata: DlnaTrackMetadata) = host.onMain {
        val p = host.player() ?: throw DlnaProtocol.fault(501, "player not ready")
        host.cancelPendingPlayback()
        val activeUsb = host.hasActiveUsbOutput(p)
        usbTeardown.release(activeUsb) {
            // pause() can synchronously call releaseDacForInactivity and stop().
            // Clear play intent before replacing the queue even on Android audio.
            if (p.playWhenReady) p.pause()
            if (activeUsb && p.playbackState != Player.STATE_IDLE) host.stopPlayer("dlnaSetAVTransportURI")
        }
        // A new current URI invalidates any previously queued gapless next track.
        nextUri = null
        nextMetadataXml = ""
        nextDurationMs = 0L
        p.setMediaItem(itemFactory(uri, metadata))
        metadataUri = uri
        this.metadataXml = metadataXmlFor(uri, metadataXml, metadata)
        metadataDurationMs = metadata.durationMs.coerceAtLeast(0L)
        explicitStop = true
        Unit
    }

    override fun setNextUri(uri: String, metadataXml: String, metadata: DlnaTrackMetadata) = host.onMain {
        val p = host.player() ?: return@onMain Unit
        val current = p.currentMediaItem ?: return@onMain Unit
        promoteNextIfCurrent(p)
        if (current.mediaId == uri) {
            // Streaming bridges (pa-dlna) reuse one live HTTP stream and only
            // update the current item's metadata.
            val displayTitle = metadata.title.ifBlank { DlnaProtocol.displayTitleFromUri(uri) }
            val metadataBuilder = current.mediaMetadata.buildUpon()
                .setTitle(displayTitle)
                .setArtist(metadata.artist.takeIf { it.isNotBlank() })
                .setAlbumTitle(metadata.album.takeIf { it.isNotBlank() })
                .setArtworkUri(metadata.albumArtUri.takeIf { DlnaProtocol.isHttpUrl(it) }?.let(Uri::parse))
            val updated = current.buildUpon().setMediaMetadata(metadataBuilder.build()).build()
            p.replaceMediaItem(p.currentMediaItemIndex, updated)
            metadataUri = uri
            this.metadataXml = metadataXmlFor(uri, metadataXml, metadata)
            metadataDurationMs = metadata.durationMs.coerceAtLeast(0L)
            return@onMain Unit
        }
        // A different URI is the gapless next track. Only queue it behind a
        // track this renderer loaded; local/MPD playback owns the shared queue.
        if (current.mediaId != metadataUri) return@onMain Unit
        val item = itemFactory(uri, metadata)
        val queuedIndex = queuedNextIndex(p)
        if (queuedIndex != null) {
            p.replaceMediaItem(queuedIndex, item)
        } else {
            p.addMediaItem(p.currentMediaItemIndex + 1, item)
        }
        nextUri = uri
        nextMetadataXml = metadataXmlFor(uri, metadataXml, metadata)
        nextDurationMs = metadata.durationMs.coerceAtLeast(0L)
        Unit
    }

    override fun clearNextUri() = host.onMain {
        clearNext(host.player())
        Unit
    }

    override fun play() = host.onMain {
        val p = host.player() ?: throw DlnaProtocol.fault(501, "player not ready")
        if (p.mediaItemCount == 0) throw DlnaProtocol.fault(701, "No media loaded")
        explicitStop = false
        host.cancelDeferredPlayback()
        val remainingMs = usbTeardown.remainingMs()
        if (remainingMs > 0) {
            val id = p.currentMediaItem?.mediaId
            host.scheduleDlnaPlay(remainingMs) {
                if (!explicitStop && host.player() === p && id != null &&
                    p.currentMediaItem?.mediaId == id) startPlayback(p)
            }
            return@onMain Unit
        }
        startPlayback(p)
        Unit
    }

    override fun pause() = host.onMain {
        val p = host.player() ?: throw DlnaProtocol.fault(501, "player not ready")
        if (p.mediaItemCount == 0) throw DlnaProtocol.fault(701, "No media loaded")
        host.cancelPendingPlayback()
        explicitStop = false
        usbTeardown.release(host.hasActiveUsbOutput(p) && p.playWhenReady) { p.pause() }
        Unit
    }

    override fun stop() = host.onMain {
        val p = host.player() ?: throw DlnaProtocol.fault(501, "player not ready")
        explicitStop = true
        clearNext(p)
        usbTeardown.release(host.hasActiveUsbOutput(p)) { host.stopPlayer("dlnaStop") }
        Unit
    }

    override fun seekTo(positionMs: Long) = host.onMain {
        val p = host.player() ?: throw DlnaProtocol.fault(501, "player not ready")
        if (p.mediaItemCount == 0) throw DlnaProtocol.fault(701, "No media loaded")
        p.seekTo(positionMs.coerceAtLeast(0L))
        Unit
    }

    override fun setVolume(volume: Int) = host.onMain {
        this.volume.set(volume, host.usbVolumeFixed())
        host.applyGain(this.volume.gain)
        Unit
    }

    override fun setMute(muted: Boolean) = host.onMain {
        this.volume.muted = muted
        host.applyGain(this.volume.gain)
        Unit
    }

    override fun setPlayMode(mode: String) = host.onMain {
        val p = host.player() ?: throw DlnaProtocol.fault(501, "player not ready")
        when (mode) {
            "NORMAL" -> {
                p.repeatMode = Player.REPEAT_MODE_OFF
                p.shuffleModeEnabled = false
            }
            "REPEAT_ONE" -> {
                p.repeatMode = Player.REPEAT_MODE_ONE
                p.shuffleModeEnabled = false
            }
            "REPEAT_ALL" -> {
                p.repeatMode = Player.REPEAT_MODE_ALL
                p.shuffleModeEnabled = false
            }
            "SHUFFLE" -> {
                if (p.repeatMode != Player.REPEAT_MODE_OFF) p.repeatMode = Player.REPEAT_MODE_OFF
                p.shuffleModeEnabled = true
            }
        }
        Unit
    }

    /** Promotes a queued next track that already became current (callback ordering). */
    fun promoteNextIfCurrent(p: Player?) {
        val current = p?.currentMediaItem ?: return
        if (current.mediaId != nextUri) return
        if (queuedNextIndex(p) != null) return
        metadataUri = nextUri
        metadataXml = nextMetadataXml
        metadataDurationMs = nextDurationMs
        nextUri = null
        nextMetadataXml = ""
        nextDurationMs = 0L
    }

    private fun buildSnapshot(): DlnaSnapshot {
        val p = host.player()
        val item = p?.currentMediaItem
        if (p == null || item == null) {
            return DlnaSnapshot(
                hasMedia = false,
                transportState = "NO_MEDIA_PRESENT",
                volume = volume.reported(host.usbVolumeFixed()),
                muted = volume.muted,
                playMode = if (p != null) currentPlayMode(p) else "NORMAL",
                actions = ""
            )
        }
        val state = if (host.isWaitingForDlnaPlay()) {
            "TRANSITIONING"
        } else when (p.playbackState) {
            Player.STATE_BUFFERING -> "TRANSITIONING"
            Player.STATE_READY -> when {
                p.isPlaying -> "PLAYING"
                p.playWhenReady -> "TRANSITIONING"
                else -> "PAUSED_PLAYBACK"
            }
            Player.STATE_ENDED -> "STOPPED"
            Player.STATE_IDLE -> if (!explicitStop && !p.playWhenReady) "PAUSED_PLAYBACK" else "STOPPED"
            else -> "STOPPED"
        }
        val uri = item.mediaId
        val mm = item.mediaMetadata
        val queuedNext = queuedNextIndex(p) != null
        val xml = when {
            uri == metadataUri && metadataXml.isNotBlank() -> metadataXml
            uri == nextUri && nextMetadataXml.isNotBlank() -> nextMetadataXml
            else -> {
                val title = mm.title?.toString().orEmpty()
                val artist = mm.artist?.toString().orEmpty()
                val album = mm.albumTitle?.toString().orEmpty()
                val art = mm.artworkUri?.toString().orEmpty()
                val mime = PlaylistParser.mimeTypeFor(uri).orEmpty()
                DlnaProtocol.buildDidlLite(uri, title, artist, album, art, 0L, mime)
            }
        }
        val durationMs = when {
            p.duration != C.TIME_UNSET && p.duration > 0 -> p.duration
            uri == metadataUri && metadataDurationMs > 0 -> metadataDurationMs
            uri == nextUri && nextDurationMs > 0 -> nextDurationMs
            else -> 0L
        }
        val actions = when (state) {
            "PLAYING", "TRANSITIONING" -> "Pause,Stop,Seek"
            "PAUSED_PLAYBACK", "STOPPED" -> "Play,Stop,Seek"
            else -> ""
        }
        return DlnaSnapshot(
            hasMedia = true,
            transportState = state,
            uri = uri,
            metadataXml = xml,
            durationMs = durationMs,
            positionMs = p.currentPosition.coerceAtLeast(0L),
            volume = volume.reported(host.usbVolumeFixed()),
            muted = volume.muted,
            playMode = currentPlayMode(p),
            actions = actions,
            nextUri = if (queuedNext) nextUri.orEmpty() else "",
            nextMetadataXml = if (queuedNext) nextMetadataXml else ""
        )
    }

    private fun currentPlayMode(p: Player): String =
        if (p.shuffleModeEnabled) "SHUFFLE"
        else when (p.repeatMode) {
            Player.REPEAT_MODE_ONE -> "REPEAT_ONE"
            Player.REPEAT_MODE_ALL -> "REPEAT_ALL"
            else -> "NORMAL"
        }

    private fun metadataXmlFor(uri: String, metadataXml: String, metadata: DlnaTrackMetadata): String =
        metadataXml.ifBlank {
            DlnaProtocol.buildDidlLite(
                uri = uri,
                title = metadata.title.ifBlank { DlnaProtocol.displayTitleFromUri(uri) },
                artist = metadata.artist,
                album = metadata.album,
                albumArtUri = metadata.albumArtUri,
                durationMs = metadata.durationMs,
                mimeType = metadata.mimeType
            )
        }

    private fun queuedNextIndex(p: Player): Int? {
        val pending = nextUri ?: return null
        val index = p.currentMediaItemIndex + 1
        if (index >= p.mediaItemCount) return null
        return if (p.getMediaItemAt(index).mediaId == pending) index else null
    }

    private fun clearNext(p: Player?) {
        if (p != null) {
            promoteNextIfCurrent(p)
            queuedNextIndex(p)?.let { p.removeMediaItem(it) }
        }
        nextUri = null
        nextMetadataXml = ""
        nextDurationMs = 0L
    }

    private fun startPlayback(p: Player) {
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
    }
}

/** Builds the MediaItem for a DLNA current/next URI. */
internal fun createDlnaMediaItem(uri: String, metadata: DlnaTrackMetadata): MediaItem {
    val displayTitle = metadata.title.ifBlank { DlnaProtocol.displayTitleFromUri(uri) }
    val builder = DlnaPlayback.mark(MediaMetadata.Builder().setTitle(displayTitle))
    if (metadata.artist.isNotBlank()) builder.setArtist(metadata.artist)
    if (metadata.album.isNotBlank()) builder.setAlbumTitle(metadata.album)
    if (DlnaProtocol.isHttpUrl(metadata.albumArtUri)) {
        builder.setArtworkUri(Uri.parse(metadata.albumArtUri))
    }
    return MediaItem.Builder()
        .setMediaId(uri)
        .setUri(Uri.parse(uri))
        .setMediaMetadata(builder.build())
        .build()
}
