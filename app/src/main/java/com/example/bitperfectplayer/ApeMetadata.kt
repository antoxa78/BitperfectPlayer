package com.example.bitperfectplayer

import android.content.Context
import android.net.Uri
import org.json.JSONObject

/** Reads APEv2/ID3 fields with the same native decoder used for playback. */
internal object ApeMetadata {
    data class Result(val metadata: BasicMetadata, val durationMs: Long)

    fun read(context: Context, uri: Uri): Result? {
        val access = try {
            ApeSupport.openAccess(uri.toString(), context)
        } catch (_: Exception) {
            return null
        }
        var decoder: ApeDecoder? = null
        return try {
            decoder = ApeDecoder.open(access)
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
                access.close()
            } catch (_: Exception) {
            }
        }
    }
}
