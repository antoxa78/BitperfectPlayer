package com.antoxa78.bitperfectplayer

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException

/** A decoded APE source, optionally limited to an `.apl` link's block range. */
internal data class ApeInput(
    val access: SacdRandomAccess,
    val startBlock: Long = -1L,
    val finishBlock: Long = -1L,
)

/** URI/mime helpers for Monkey's Audio playback. */
internal object ApeSupport {
    const val MIME = "audio/x-ape"

    private const val LINK_HEADER = "[Monkey's Audio Image Link File]"
    private const val LINK_READ_BYTES = 4096

    private data class Link(
        val imageFile: String,
        val startBlock: Int,
        val finishBlock: Int,
    )

    fun isApeUri(uriString: String?): Boolean = ApeExtractor.isApeUri(uriString)

    fun isApeMime(mime: String?): Boolean = when (mime?.lowercase()) {
        MIME, "audio/ape", "audio/x-monkeys-audio", "audio/monkeys-audio" -> true
        else -> false
    }

    fun canOpen(uri: String, context: Context?): Boolean =
        WavPackSupport.canOpen(uri, context)

    /**
     * Opens a normal `.ape`/`.mac` directly, or resolves an `.apl` link file
     * and opens the source image at the link's block range.
     */
    fun openInput(uri: String, context: Context?): ApeInput {
        if (!ApeExtractor.isApeLinkUri(uri)) {
            return ApeInput(WavPackSupport.openAccess(uri, context, "Monkey's Audio"))
        }

        val linkAccess = WavPackSupport.openAccess(uri, context, "APE link")
        val text = try {
            val buffer = ByteArray(LINK_READ_BYTES)
            val read = linkAccess.read(0L, buffer, buffer.size)
            String(buffer, 0, read.coerceAtLeast(0), Charsets.UTF_8)
        } finally {
            try {
                linkAccess.close()
            } catch (_: Exception) {
            }
        }

        val link = parseLink(text)
            ?: throw IOException("Invalid Monkey's Audio link file: ${SmbUris.publicPath(uri)}")
        val imageUri = resolveLinkImage(uri, link.imageFile)
            ?: throw IOException("Unsupported APE link path: ${SmbUris.publicPath(uri)}")
        val access = WavPackSupport.openAccess(imageUri, context, "Monkey's Audio")
        return ApeInput(access, link.startBlock.toLong(), link.finishBlock.toLong())
    }

    /** Kept for callers that only need a plain APE stream. */
    fun openAccess(uri: String, context: Context?): SacdRandomAccess =
        openInput(uri, context).access

    private fun parseLink(text: String): Link? {
        if (text.lineSequence().none { it.trim().equals(LINK_HEADER, ignoreCase = true) }) {
            return null
        }
        var imageFile: String? = null
        var startBlock: Int? = null
        var finishBlock: Int? = null
        for (line in text.lineSequence()) {
            field(line, "Image File=")?.let { imageFile = it }
            field(line, "Start Block=")?.let { startBlock = it.toIntOrNull() }
            field(line, "Finish Block=")?.let { finishBlock = it.toIntOrNull() }
        }
        val image = imageFile?.trim().orEmpty()
        val start = startBlock ?: return null
        val finish = finishBlock ?: return null
        if (image.isEmpty() || finish <= start) return null
        return Link(image, start, finish)
    }

    /** Returns the value of an exact `Name=` prefix, case-insensitively. */
    private fun field(line: String, prefix: String): String? {
        val trimmed = line.trim()
        if (!trimmed.startsWith(prefix, ignoreCase = true)) return null
        return trimmed.substring(prefix.length).trim()
    }

    private fun resolveLinkImage(linkUri: String, imageFile: String): String? {
        val image = imageFile.replace('\\', '/')
        if (image.contains("://")) return image

        val link = Uri.parse(linkUri)
        return when (link.scheme?.lowercase()) {
            "smb" -> {
                if (image.startsWith("/")) return null
                val base = linkUri.substringBeforeLast('/', "")
                "$base/$image"
            }

            "http", "https" -> {
                if (image.startsWith("/")) return null
                val base = linkUri.substringBeforeLast('/', "")
                "$base/$image"
            }

            "file" -> {
                val parent = link.path?.let(::File)?.parentFile ?: return null
                Uri.fromFile(File(parent, image)).toString()
            }

            // Document providers do not expose a stable relative path API here.
            "content" -> null

            null -> {
                val parent = File(linkUri).parentFile ?: return null
                File(parent, image).path
            }

            else -> null
        }
    }
}
