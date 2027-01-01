package com.antoxa78.bitperfectplayer

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ResumeQueueTest {
    private val prefs = FakeSharedPreferences()
    private val settings = AppSettings(prefs)

    private fun item(id: String, title: String, artist: String = "Artist") = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(artist).build())
        .build()

    @Test fun selectionAndPositionDoNotRewriteSerializedQueue() {
        settings.commitQueueSnapshot(
            queueJson = """[{"mediaId":"a"},{"mediaId":"b"}]""",
            uri = "a",
            title = "First",
            artist = "One",
            index = 0,
            position = 1_200L,
        )
        assertEquals(1, prefs.writes["last_played_queue"])
        val queueJson = prefs.getString("last_played_queue", null)

        settings.updateQueueSelection(
            index = 1,
            position = 3_400L,
            uri = "b",
            title = "Second",
            artist = "Two",
        )
        assertEquals(1, prefs.writes["last_played_queue"])
        assertEquals(queueJson, prefs.getString("last_played_queue", null))
        assertEquals(1, settings.lastPlayedIndex)
        assertEquals(3_400L, settings.lastPlayedPosition)
        assertEquals("b", settings.lastPlayedUri)
        assertEquals("Second", settings.lastPlayedTitle)
        assertEquals("Two", settings.lastPlayedArtist)

        settings.updateQueuePosition(1, 4_500L, sync = true)
        assertEquals(1, prefs.writes["last_played_queue"])
        assertEquals(4_500L, settings.lastPlayedPosition)
    }

    @Test fun restoreRespectsUsbIdlePrepareGate() {
        val items = listOf(item("a", "First"), item("b", "Second"))
        val saved = ResumeQueue.Saved(items, 1, 2_300L)

        val paused = TestPlayer()
        QueuePersistence.restorePlayer(paused.player, saved) { false }
        assertEquals(1, paused.index)
        assertEquals(2_300L, paused.positionMs)
        assertEquals(listOf("setMediaItems"), paused.calls)

        val prepared = TestPlayer()
        QueuePersistence.restorePlayer(prepared.player, saved) { true }
        assertEquals(listOf("setMediaItems", "prepare"), prepared.calls)
    }

    @Test fun asyncLoadRunsOffCallerThreadAndHandlesMissingQueue() {
        settings.lastPlayedQueue = null
        val threadName = AtomicReference<String>()
        val delivered = AtomicReference<ResumeQueue.Saved?>()
        val deliveredThread = AtomicReference<String>()
        val latch = CountDownLatch(1)
        ResumeQueue.loadAsync(
            settings,
            deliver = { work ->
                threadName.set(Thread.currentThread().name)
                work.run()
            },
        ) {
            delivered.set(it)
            deliveredThread.set(Thread.currentThread().name)
            latch.countDown()
        }
        assertTrue(latch.await(3, TimeUnit.SECONDS))
        assertEquals("resume-queue-loader", threadName.get())
        assertNull(delivered.get())
        assertEquals("resume-queue-loader", deliveredThread.get())
    }
}
