package com.example.bitperfectplayer

import android.content.SharedPreferences
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

internal object ResumeQueue {
    // Shared across service recreation: an old service cannot finish a write after a new one.
    private val writer = Executors.newSingleThreadExecutor()
    // Assigned on the player looper; confirmed on the writer only after storing a complete snapshot.
    @Volatile private var generation = 0L
    private var storedGeneration = 0L

    fun save(settings: SharedPreferences, player: Player, position: Long, onSaved: () -> Unit) {
        val items = List(player.mediaItemCount, player::getMediaItemAt)
        val index = player.currentMediaItemIndex
        val version = ++generation
        writer.execute {
            if (generation != version) return@execute
            try {
                val queue = JSONArray()
                for (item in items) {
                    queue.put(JSONObject().apply {
                        PrivateCredentials.putPath(this, "mediaId", item.mediaId)
                        PrivateCredentials.putPath(this, "uri", item.localConfiguration?.uri?.toString() ?: item.mediaId)
                        put("title", item.mediaMetadata.title?.toString().orEmpty())
                        put("artist", item.mediaMetadata.artist?.toString().orEmpty())
                        put("start", item.clippingConfiguration.startPositionMs)
                        put("end", item.clippingConfiguration.endPositionMs)
                    })
                }
                val current = items.getOrNull(index)
                settings.edit().putString("last_played_queue", queue.toString())
                    .putString("last_played_uri", current?.mediaId?.let(SmbUris::publicPath))
                    .putString("last_played_title", current?.mediaMetadata?.title?.toString())
                    .putString("last_played_artist", current?.mediaMetadata?.artist?.toString())
                    .putInt("last_played_index", index).putLong("last_played_pos", position).commit()
                storedGeneration = version
                onSaved()
            } catch (e: Exception) {
                android.util.Log.w("ResumeQueue", "Queue save failed: ${e.javaClass.simpleName}")
            }
        }
    }

    fun position(settings: SharedPreferences, index: Int, position: Long, sync: Boolean) {
        val version = generation
        val write = writer.submit {
            if (version != storedGeneration) return@submit
            val edit = settings.edit().putInt("last_played_index", index).putLong("last_played_pos", position)
            if (sync) edit.commit() else edit.apply()
        }
        if (sync) write.get()
    }

    fun flush() { writer.submit {}.get() }

    data class Saved(val items: List<MediaItem>, val index: Int, val position: Long)

    fun load(settings: SharedPreferences): Saved? {
        val snapshot = settings.all
        val json = snapshot["last_played_queue"] as? String ?: return null
        val items = decode(JSONArray(json))
        if (items.isEmpty()) return null
        return Saved(items, ((snapshot["last_played_index"] as? Int) ?: 0).coerceIn(items.indices),
            (snapshot["last_played_pos"] as? Long ?: 0L).coerceAtLeast(0L))
    }

    fun decode(queue: JSONArray): List<MediaItem> = buildList {
        for (i in 0 until queue.length()) {
            val entry = queue.optJSONObject(i)
            val id = entry?.let { PrivateCredentials.path(it, "mediaId") } ?: queue.optString(i)
            val uri = entry?.let { PrivateCredentials.path(it, "uri", id) } ?: id
            if (uri.isBlank()) continue
            val fallback = Uri.decode(uri.substringAfterLast('/')).substringBeforeLast('.')
            val meta = MediaMetadata.Builder().setTitle(entry?.optString("title").orEmpty().ifBlank { fallback })
            entry?.optString("artist")?.takeIf(String::isNotBlank)?.let(meta::setArtist)
            val builder = MediaItem.Builder().setMediaId(id.ifEmpty { uri }).setUri(uri)
                .setMediaMetadata(meta.build()).setMimeType(PlaylistParser.mimeTypeFor(uri))
            val start = entry?.optLong("start") ?: 0
            val end = entry?.optLong("end", C.TIME_UNSET) ?: C.TIME_UNSET
            if (start > 0 || end >= 0) {
                val clip = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(start)
                if (end >= 0) clip.setEndPositionMs(end)
                builder.setClippingConfiguration(clip.build())
            }
            add(builder.build())
        }
    }
}
