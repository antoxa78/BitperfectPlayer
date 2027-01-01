package com.antoxa78.bitperfectplayer

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import jcifs.smb.SmbFile
import java.io.File
import java.io.IOException

/**
 * WavPack-specific plumbing: turning a media URI into a seekable source for
 * [WavPackExtractor].
 *
 * The extractor reads through a [SacdRandomAccess] rather than a Media3 `DataSource`
 * because seeking needs arbitrary byte access, which `ExtractorInput` does not offer.
 * The interface and its SMB/local backends are shared with the SACD path; only the
 * `content://` backend and the dispatch below are specific to this file.
 */
object WavPackSupport {

    fun canOpen(uri: String, context: Context?): Boolean = when (Uri.parse(uri).scheme?.lowercase()) {
        null, "file", "smb", "http", "https" -> true
        "content" -> context != null
        else -> false
    }

    /** Called on the loader thread; open failures are reported through its normal retry policy. */
    fun openAccess(
        uri: String,
        context: Context?,
        description: String = "WavPack",
    ): SacdRandomAccess = try {
        when {
            uri.startsWith("smb://", ignoreCase = true) ->
                SmbSacdRandomAccess(SmbFile(uri, SmbContext.getContextForUri(uri)))

            uri.startsWith("content://", ignoreCase = true) -> openContent(uri, context)

            uri.startsWith("http://", ignoreCase = true) ||
                uri.startsWith("https://", ignoreCase = true) -> HttpSacdRandomAccess(uri)

            else -> {
                val path = if (uri.startsWith("file:", ignoreCase = true)) {
                    uri.toUri().path ?: throw IOException("Missing WavPack file path")
                } else {
                    uri
                }
                LocalSacdRandomAccess(File(path))
            }
        }
    } catch (e: Exception) {
        throw IOException("Cannot open $description source ${SmbUris.publicPath(uri)}: ${e.javaClass.simpleName}")
    }

    private fun openContent(uri: String, context: Context?): SacdRandomAccess {
        val afd = context?.contentResolver?.openAssetFileDescriptor(Uri.parse(uri), "r")
            ?: throw IOException("No asset descriptor")
        try {
            return ContentResolverRandomAccess(afd)
        } catch (t: Throwable) {
            afd.close()
            throw t
        }
    }
}
