package com.example.bitperfectplayer

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class ReleaseRegressionTest {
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
