package com.antoxa78.bitperfectplayer

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import org.json.JSONObject

/** Reads APEv2/ID3 fields with the same native decoder used for playback. */
internal object ApeMetadata {
    data class Result(val metadata: BasicMetadata, val durationMs: Long)

    fun read(context: Context, uri: Uri): Result? {
        val input = try {
            ApeSupport.openInput(uri.toString(), context)
        } catch (_: Exception) {
            return null
        }
        var decoder: ApeDecoder? = null
        return try {
            decoder = ApeDecoder.open(input.access, input.startBlock, input.finishBlock)
            val tag = JSONObject(decoder.readTagsJson())
            fun text(key: String): String? =
                tag.optString(key).takeIf { it.isNotEmpty() }
            Result(
                metadata = BasicMetadata(
                    title = text("title"),
                    artist = text("artist"),
                    album = text("album"),
                    trackNumber = tag.optInt("track", 0).takeIf { it > 0 },
                    discNumber = tag.optInt("disc", 0).takeIf { it > 0 },
                    artwork = decoder.readCoverArt(),
                ),
                durationMs = decoder.info.lengthMs.toLong(),
            )
        } catch (_: Exception) {
            null
        } finally {
            try {
                decoder?.close()
            } catch (_: Exception) {
            }
            try {
                input.access.close()
            } catch (_: Exception) {
            }
        }
    }

    /** Adds embedded APE cover art to CUE tracks that share one source image. */
    fun attachArtwork(context: Context, items: List<MediaItem>): List<MediaItem> {
        if (items.isEmpty()) return items
        val cache = HashMap<String, ByteArray?>()
        return items.map { item ->
            if (item.mediaMetadata.artworkData != null) return@map item
            val uri = item.localConfiguration?.uri?.toString() ?: return@map item
            if (!ApeSupport.isApeUri(uri)) return@map item
            val art = cache.getOrPut(uri) { readArtwork(context, Uri.parse(uri)) }
            if (art == null) item else item.buildUpon()
                .setMediaMetadata(
                    item.mediaMetadata.buildUpon()
                        .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        .build()
                )
                .build()
        }
    }

    fun readArtwork(context: Context, uri: Uri): ByteArray? {
        val input = try {
            ApeSupport.openInput(uri.toString(), context)
        } catch (_: Exception) {
            return null
        }
        var decoder: ApeDecoder? = null
        return try {
            decoder = ApeDecoder.open(input.access, input.startBlock, input.finishBlock)
            decoder.readCoverArt()?.takeIf { it.size <= Artwork.MAX_BYTES }
        } catch (_: Exception) {
            null
        } finally {
            try {
                decoder?.close()
            } catch (_: Exception) {
            }
            try {
                input.access.close()
            } catch (_: Exception) {
            }
        }
    }
}
