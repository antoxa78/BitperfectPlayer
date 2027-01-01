package com.antoxa78.bitperfectplayer

import androidx.media3.common.Player
import java.net.URI
import java.net.URLDecoder

/**
 * Identifies where the currently playing item comes from so every UI surface
 * can show the same source indicator for DLNA casts, network shares and
 * external drives.
 *
 * DLNA casts are marked explicitly in [DlnaPlayback] because their URL is an
 * ordinary HTTP stream. SMB shares and removable volumes are classified from
 * the MediaItem URI/mediaId, which works for every queue source (file browser,
 * playlists, CUE sheets, library scan, MPD server).
 */
object PlaybackSource {

    enum class Kind(
        val message: String,
        val shortMessage: String,
        val iconRes: Int,
    ) {
        DLNA(
            DlnaPlayback.MESSAGE,
            DlnaPlayback.SHORT_MESSAGE,
            R.drawable.ic_lan_control,
        ),
        NETWORK_SHARE(
            "Playing from network share",
            "Network share",
            R.drawable.ic_network_music,
        ),
        EXTERNAL_DRIVE(
            "Playing from external drive",
            "External drive",
            R.drawable.ic_usb,
        ),
    }

    fun current(player: Player?): Kind? {
        if (player == null) return null
        if (DlnaPlayback.isDlna(player)) return Kind.DLNA
        val item = player.currentMediaItem ?: return null
        return fromMediaItem(item.mediaId, item.localConfiguration?.uri?.toString())
    }

    internal fun fromMediaItem(mediaId: String?, uri: String?): Kind? =
        fromUri(uri) ?: fromUri(mediaId)

    fun fromUri(uri: String?): Kind? {
        val text = uri?.trim().orEmpty()
        if (text.isEmpty()) return null
        val lower = text.lowercase()
        return when {
            lower.startsWith("smb://") || lower.startsWith("cifs://") ->
                Kind.NETWORK_SHARE
            lower.startsWith("content://") -> classifyContentUri(text)
            lower.startsWith("file://") ->
                if (isExternalPath(filePath(text))) Kind.EXTERNAL_DRIVE else null
            text.startsWith("/") ->
                if (isExternalPath(text)) Kind.EXTERNAL_DRIVE else null
            else -> null
        }
    }

    private fun filePath(uri: String): String? {
        runCatching { URI(uri).path }.getOrNull()?.let { if (it.isNotEmpty()) return it }
        val raw = uri.removePrefix("file://")
        return runCatching {
            URLDecoder.decode(raw.replace("+", "%2B"), Charsets.UTF_8.name())
        }.getOrNull() ?: raw
    }

    private fun isExternalPath(rawPath: String?): Boolean {
        val path = rawPath?.replace('\\', '/')?.trim().orEmpty()
        if (!path.startsWith("/")) return false
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return false
        val top = parts[0].lowercase()
        return when (top) {
            "storage" -> {
                val volume = parts.getOrNull(1)?.lowercase() ?: return false
                volume !in INTERNAL_VOLUMES && volume.toLongOrNull() == null
            }
            "mnt" -> {
                val mount = parts.getOrNull(1)?.lowercase() ?: return false
                mount !in INTERNAL_MOUNTS
            }
            "media" -> true
            else -> false
        }
    }

    private fun classifyContentUri(text: String): Kind? {
        val parsed = runCatching { URI(text) }.getOrNull() ?: return null
        if (!parsed.authority.orEmpty().equals(EXTERNAL_STORAGE_AUTHORITY, ignoreCase = true)) {
            return null
        }
        val path = parsed.path ?: return null
        val segments = path.split('/').filter { it.isNotEmpty() }
        val docId = when (segments.firstOrNull()?.lowercase()) {
            "tree", "document" -> segments.getOrNull(1)
            else -> null
        } ?: return null
        val volume = docId.substringBefore(':', "").trim().lowercase()
        if (volume.isEmpty() || volume in INTERNAL_VOLUMES || volume.toLongOrNull() != null) {
            return null
        }
        return Kind.EXTERNAL_DRIVE
    }

    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    private val INTERNAL_VOLUMES = setOf("emulated", "self", "primary", "home", "raw")
    private val INTERNAL_MOUNTS = setOf(
        "user", "emulated", "sdcard", "runtime", "pass_through",
        "vendor", "product", "system", "obb", "asec",
    )
}
