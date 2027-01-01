package com.antoxa78.bitperfectplayer

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Persists the playback queue and current selection.
 *
 * Writing the full queue JSON is reserved for actual timeline/playlist changes.
 * Track transitions and the periodic position saver only update the index and
 * position fields, leaving the potentially large queue string untouched.
 */
internal object ResumeQueue {
    // Shared across service recreation: an old service cannot finish a write after a new one.
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "resume-queue-writer").apply { isDaemon = true }
    }
    private val loader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "resume-queue-loader").apply { isDaemon = true }
    }
    // Assigned on the player looper; confirmed on the writer only after storing a complete snapshot.
    @Volatile private var generation = 0L
    private var storedGeneration = 0L

    /** Serializes the complete queue. Call only when the playlist itself changed. */
    fun save(settings: AppSettings, player: Player, position: Long, onSaved: () -> Unit) {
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
                settings.commitQueueSnapshot(
                    queueJson = queue.toString(),
                    uri = current?.mediaId,
                    title = current?.mediaMetadata?.title?.toString(),
                    artist = current?.mediaMetadata?.artist?.toString(),
                    index = index,
                    position = position,
                )
                storedGeneration = version
                onSaved()
            } catch (e: Exception) {
                android.util.Log.w("ResumeQueue", "Queue save failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Saves only the selected index/position; the serialized queue is not rewritten. */
    fun position(settings: AppSettings, index: Int, position: Long, sync: Boolean) {
        val version = generation
        val write = writer.submit {
            if (version != storedGeneration) return@submit
            settings.updateQueuePosition(index, position, sync)
        }
        if (sync) write.get()
    }

    /**
     * Saves the selected track metadata and position after a track transition,
     * without rewriting the serialized queue.
     */
    fun selection(
        settings: AppSettings,
        player: Player,
        position: Long,
    ) {
        val item = player.currentMediaItem
        val index = player.currentMediaItemIndex
        val version = generation
        writer.submit {
            if (version != storedGeneration) return@submit
            settings.updateQueueSelection(
                index = index,
                position = position,
                uri = item?.mediaId,
                title = item?.mediaMetadata?.title?.toString(),
                artist = item?.mediaMetadata?.artist?.toString(),
            )
        }
    }

    fun flush() { writer.submit {}.get() }

    data class Saved(val items: List<MediaItem>, val index: Int, val position: Long)

    fun load(settings: AppSettings): Saved? {
        val json = settings.lastPlayedQueue
        if (json.isNullOrBlank()) return null
        val items = decode(JSONArray(json))
        if (items.isEmpty()) return null
        return Saved(
            items,
            settings.lastPlayedIndex.coerceIn(items.indices),
            settings.lastPlayedPosition.coerceAtLeast(0L),
        )
    }

    /**
     * Parses a persisted queue on the dedicated loader thread. [deliver] decides
     * which thread receives the decoded result (callers post it to the main thread).
     */
    fun loadAsync(settings: AppSettings, deliver: (Runnable) -> Unit, onLoaded: (Saved?) -> Unit) {
        loader.execute {
            val saved = try {
                load(settings)
            } catch (e: Exception) {
                android.util.Log.w("ResumeQueue", "Queue load failed: ${e.javaClass.simpleName}")
                null
            }
            deliver(Runnable { onLoaded(saved) })
        }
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
