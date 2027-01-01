package com.antoxa78.bitperfectplayer

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class ReleaseRegressionTest {
    @Test fun playlistRejectsStaleClicksAfterRemoteReplacementAndClear() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val player = androidx.media3.exoplayer.ExoPlayer.Builder(context).build()
            try {
                val parent = android.widget.FrameLayout(context)
                fun item(id: String) = androidx.media3.common.MediaItem.Builder()
                    .setMediaId(id).setUri("file:///$id.flac").build()
                player.setMediaItems(listOf(item("first"), item("second")))
                val adapter = NowPlayingActivity.PlaylistAdapter(player)
                val first = adapter.getView(0, null, parent)
                assertTrue(adapter.matches(0, first))
                player.setMediaItem(item("replacement"))
                val second = adapter.getView(1, null, parent) // before the timeline callback
                assertFalse(adapter.matches(1, second))
                adapter.refresh()
                assertEquals(1, adapter.count)
                assertFalse(adapter.matches(0, first))
                val replacement = adapter.getView(0, first, parent)
                assertTrue(adapter.matches(0, replacement))
                player.clearMediaItems()
                adapter.refresh()
                assertEquals(0, adapter.count)
                assertFalse(adapter.matches(0, replacement))
            } finally {
                player.release()
            }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun usbPermissionSettingStillTargetsTheOriginalComponent() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val alias = DacPermissionMemory.component(context)
        assertEquals("com.example.bitperfectplayer.UsbAttachActivity", alias.className)
        val info = context.packageManager.getActivityInfo(alias,
            android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS or android.content.pm.PackageManager.GET_META_DATA)
        assertEquals(UsbAttachActivity::class.java.name, info.targetActivity)
        assertTrue(info.exported)
        assertEquals(R.xml.usb_audio_device_filter,
            info.metaData.getInt(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED))
    }

    @Test fun preservesTitleCommasAndParsesRealPlsKeys() {
        val m3u = "#EXTM3U\n#EXTINF:-1 group-title=\"Jazz, Live\",Artist - One, Two\nhttps://example.org/live\n"
        val item = PlaylistParser.parseM3uFromStream(m3u.byteInputStream()).single()
        assertEquals("Artist", item.mediaMetadata.artist)
        assertEquals("One, Two", item.mediaMetadata.title)
        val pls = "[playlist]\nFile12=https://example.org/b\nFile2=https://example.org/a\n"
        for (count in listOf("", "NumberOfEntries=2147483647\n")) {
            val items = PlaylistParser.parsePlsFromStream((pls + count).byteInputStream())
            assertEquals(listOf("https://example.org/a", "https://example.org/b"), items.map { it.mediaId })
        }
        assertTrue(PlaylistParser.parseM3uFromStream(ByteArray((4 shl 20) + 1).inputStream()).isEmpty())
    }

    @Test fun restoresLegacyQueueAndClipping() {
        val queue = JSONArray().put("file:///media/Old%20Track.wv")
            .put(JSONObject().put("mediaId", "track-two").put("uri", "https://example.org/audio.flac")
                .put("start", 1000L).put("end", 2000L))
        val items = ResumeQueue.decode(queue)
        assertEquals("Old Track", items.first().mediaMetadata.title)
        assertEquals("audio/x-wavpack", items.first().localConfiguration?.mimeType)
        assertEquals("track-two", items.last().mediaId)
        assertEquals(1000L, items.last().clippingConfiguration.startPositionMs)
        assertEquals(2000L, items.last().clippingConfiguration.endPositionMs)
        assertTrue(ResumeQueue.decode(JSONArray()).isEmpty())
    }

    @Test fun queueSelectionUpdateDoesNotRewriteSerializedQueue() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("release_queue_regression", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val settings = AppSettings(prefs)
            settings.commitQueueSnapshot(
                queueJson = """[{"mediaId":"a"},{"mediaId":"b"}]""",
                uri = "a", title = "First", artist = "One", index = 0, position = 1200L,
            )
            val originalQueue = prefs.getString("last_played_queue", null)
            settings.updateQueueSelection(1, 3400L, "b", "Second", "Two")
            assertEquals(originalQueue, prefs.getString("last_played_queue", null))
            assertEquals(1, settings.lastPlayedIndex)
            assertEquals(3400L, settings.lastPlayedPosition)
            assertEquals("Second", settings.lastPlayedTitle)
            settings.updateQueuePosition(1, 4500L, sync = true)
            assertEquals(originalQueue, prefs.getString("last_played_queue", null))
            assertEquals(4500L, settings.lastPlayedPosition)
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun limitsArtworkInputAndDecodedDimensions() {
        assertNull(Artwork.read(ByteArray(1025).inputStream(), 1024))
        assertEquals(1024, Artwork.read(ByteArray(1024).inputStream(), 1024)?.size)
        val source = Bitmap.createBitmap(2048, 512, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream()
        source.compress(Bitmap.CompressFormat.PNG, 100, encoded)
        source.recycle()
        val result = Artwork.decode(encoded.toByteArray())!!
        assertEquals(1024, result.width)
        assertEquals(256, result.height)
        result.recycle()
    }
}
