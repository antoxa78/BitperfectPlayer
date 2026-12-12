package com.example.bitperfectplayer

import android.content.Context

/** URI/mime helpers for Monkey's Audio playback. */
internal object ApeSupport {
    const val MIME = "audio/x-ape"

    fun isApeUri(uriString: String?): Boolean = ApeExtractor.isApeUri(uriString)

    fun isApeMime(mime: String?): Boolean = when (mime?.lowercase()) {
        MIME, "audio/ape", "audio/x-monkeys-audio", "audio/monkeys-audio" -> true
        else -> false
    }

    fun canOpen(uri: String, context: Context?): Boolean =
        WavPackSupport.canOpen(uri, context)

    /** Opens the same seekable local/SMB/content source used by WavPack/SACD. */
    fun openAccess(uri: String, context: Context?): SacdRandomAccess =
        WavPackSupport.openAccess(uri, context, "Monkey's Audio")
}
