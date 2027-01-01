package com.antoxa78.bitperfectplayer

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.media3.common.Player

/** Retire only grants removed from our folder list, after their last queued/saved use. */
internal object FolderGrants {
    private const val PENDING = "removed_folder_grants"

    fun removed(ctx: Context, root: String, player: Player?) {
        if (!root.startsWith("content://")) return
        val prefs = ctx.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)
        val pending = prefs.getStringSet(PENDING, emptySet()).orEmpty() + root.trimEnd('/')
        prefs.edit().putStringSet(PENDING, pending).apply()
        reconcile(ctx, player)
    }

    // All callers are on the main thread, like the Player.
    fun reconcile(ctx: Context, player: Player?) {
        val prefs = ctx.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)
        val pending = prefs.getStringSet(PENDING, emptySet()).orEmpty()
        if (pending.isEmpty()) return
        val saved = listOf("music_folders", "recent_list", "last_played_queue").map {
            prefs.getString(it, "").orEmpty().replace("\\/", "/")
        }
        val remaining = pending.toMutableSet()
        for (root in pending) {
            if (saved.any { it.contains("$root/") || it.contains("\"$root\"") }) continue
            if (player != null && (0 until player.mediaItemCount).any { i ->
                    val item = player.getMediaItemAt(i)
                    item.localConfiguration?.uri?.toString()?.startsWith("$root/") == true ||
                        item.mediaId.contains("$root/")
                }) continue
            try {
                ctx.contentResolver.releasePersistableUriPermission(Uri.parse(root), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) { /* Already revoked by the provider. */ }
            remaining.remove(root)
        }
        if (remaining.size != pending.size) prefs.edit().putStringSet(PENDING, remaining).apply()
    }
}
