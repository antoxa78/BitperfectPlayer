package com.antoxa78.bitperfectplayer

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject

/**
 * Playback queue side-data owned by the service: the recent-files list and
 * asynchronous restoration of the persisted queue. The serialized queue itself
 * lives in [ResumeQueue].
 */
internal class QueuePersistence(context: Context) {
    private val context = context.applicationContext
    private val settings = this.context.appSettings()

    /** Records the current track in the bounded recent-files history. */
    fun rememberRecent(mediaItem: MediaItem?, icy: IcyStreamInfo?) {
        val uri = mediaItem?.mediaId ?: return
        if (uri.startsWith("action:")) return
        if (!settings.recentFilesEnabled) return
        val icyTitle = icy?.takeIf { it.mediaId == uri }?.title
        val title = icyTitle?.takeIf { it.isNotBlank() }
            ?: mediaItem.mediaMetadata.title?.toString()
            ?: "Unknown"
        val artist = mediaItem.mediaMetadata.artist?.toString() ?: ""
        try {
            val arr = JSONArray(settings.recentList ?: "[]")
            val newArr = JSONArray()
            newArr.put(JSONObject().apply {
                PrivateCredentials.putPath(this, "uri", uri)
                put("title", title)
                put("artist", artist)
            })
            for (i in 0 until arr.length()) {
                if (newArr.length() >= RECENT_LIST_MAX) break
                if (PrivateCredentials.path(arr.getJSONObject(i), "uri") != uri) {
                    newArr.put(arr.getJSONObject(i))
                }
            }
            settings.recentList = newArr.toString()
        } catch (_: Exception) {
            // Corrupt recent history must never affect playback.
        }
    }

    /** Parses the saved queue off the main thread, then delivers on the main thread. */
    fun loadSavedQueue(onMain: (() -> Unit) -> Unit, onLoaded: (ResumeQueue.Saved?) -> Unit) =
        ResumeQueue.loadAsync(
            settings,
            deliver = { runnable -> onMain { runnable.run() } },
            onLoaded = onLoaded,
        )

    /** Applies a decoded queue to an empty player; [shouldPrepare] preserves the USB idle rule. */
    fun restoreInto(player: Player, saved: ResumeQueue.Saved, shouldPrepare: (Player) -> Boolean) {
        restorePlayer(player, saved, shouldPrepare)
    }

    companion object {
        private const val RECENT_LIST_MAX = 20

        internal fun restorePlayer(player: Player, saved: ResumeQueue.Saved, shouldPrepare: (Player) -> Boolean) {
            player.setMediaItems(saved.items, saved.index, saved.position)
            // prepare() with playWhenReady=false still attaches an AudioTrack to the
            // USB DAC (direct-only HAL on Android 11), pinning its rate. play() from
            // IDLE auto-prepares, so a paused restore keeps the queue without that.
            if (shouldPrepare(player)) {
                player.prepare()
            }
        }
    }
}
