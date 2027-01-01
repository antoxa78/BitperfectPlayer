package com.antoxa78.bitperfectplayer

import java.net.URLDecoder

/** SMB authority handling shared by playback and MPD. Never decode the authority as a path. */
internal object SmbUris {
    private const val SCHEME = "smb://"

    fun isSmb(path: String): Boolean = path.removePrefix("/").startsWith(SCHEME, ignoreCase = true)

    /** Handles both ordinary SMB URLs and SACD track IDs containing the source URL. */
    fun publicPath(mediaId: String): String {
        val start = when {
            isSmb(mediaId) -> mediaId.indexOf(SCHEME, ignoreCase = true)
            mediaId.startsWith("sacd:") -> mediaId.indexOf(SCHEME, ignoreCase = true)
            else -> -1
        }
        if (start < 0) return mediaId
        val authority = start + SCHEME.length
        val end = authorityEnd(mediaId, authority)
        val at = mediaId.lastIndexOf('@', end - 1)
        return if (at >= authority) mediaId.removeRange(authority, at + 1) else mediaId
    }

    private fun authorityEnd(uri: String, start: Int): Int {
        val end = uri.indexOfAny(charArrayOf('/', '?', '#'), start)
        return if (end < 0) uri.length else end
    }

    fun credentialsFor(uri: String, saved: (String, String) -> Pair<String, String>?): Pair<String, String>? {
        if (!uri.startsWith(SCHEME, ignoreCase = true)) return null
        val end = authorityEnd(uri, SCHEME.length)
        val at = uri.lastIndexOf('@', end - 1)
        if (at < SCHEME.length) {
            val (server, share) = shareForLogin(uri) ?: return null
            return saved(server, share)
        }
        // Split before decoding: %3A in a username is data, not a separator.
        val info = uri.substring(SCHEME.length, at)
        val colon = info.indexOf(':')
        if (colon < 0) return null
        return decode(info.substring(0, colon)) to decode(info.substring(colon + 1))
    }

    /** Only use saved logins for an exact server (including port) and share.
     * jcifs query parameters can override the network destination. */
    private fun shareForLogin(uri: String): Pair<String, String>? {
        if (uri.any { it in "\\?" || it.isISOControl() }) return null
        val slash = uri.indexOf('/', SCHEME.length)
        if (slash < 0) return null
        val server = uri.substring(SCHEME.length, slash)
        if (server.isBlank() || '@' in server || '#' in server) return null
        val path = uri.substring(slash + 1)
        if (path.split('/').any { it == ".." }) return null
        // Match the name jcifs will actually open; it does not percent-decode paths.
        val share = path.substringBefore('/')
        if (share.isBlank() || share == "." || share == "..") return null
        return server to share
    }

    fun decodeMpdPath(uri: String): String {
        val path = uri.indexOf('/', SCHEME.length)
        if (path < 0) return uri
        return uri.substring(0, path) + decode(uri.substring(path))
    }

    private fun decode(component: String): String = try {
        URLDecoder.decode(component.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        // Older playlists can contain literal, unescaped percent signs.
        component
    }
}
