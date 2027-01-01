package com.antoxa78.bitperfectplayer

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaTransportControllerTest {
    private val metadata = DlnaTrackMetadata(title = "Title", artist = "Artist", album = "Album")

    private fun mediaItem(uri: String) = MediaItem.Builder()
        .setMediaId(uri)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(uri).build())
        .build()

    private class FakeHost(val player: TestPlayer) : DlnaTransportController.Host {
        var now = 0L
        var usbOutputActive = true
        var fixedVolume = false
        var gain = 1f
        var waiting = false
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val calls = mutableListOf<String>()

        override fun <T> onMain(block: () -> T): T = block()
        override fun player(): Player = player.player
        override fun cancelPendingPlayback() {
            calls += "cancelPending"
            scheduled.clear()
            waiting = false
        }
        override fun cancelDeferredPlayback() {
            calls += "cancelDeferred"
            scheduled.clear()
            waiting = false
        }
        override fun scheduleDlnaPlay(delayMs: Long, action: () -> Unit) {
            calls += "schedule($delayMs)"
            waiting = true
            scheduled += delayMs to action
        }
        override fun isWaitingForDlnaPlay(): Boolean = waiting
        override fun hasActiveUsbOutput(player: Player): Boolean =
            usbOutputActive && player.currentMediaItem != null && player.playbackState != Player.STATE_IDLE
        override fun stopPlayer(caller: String) {
            calls += "stop:$caller"
            player.playbackState = Player.STATE_IDLE
        }
        override fun usbVolumeFixed(): Boolean = fixedVolume
        override fun applyGain(gain: Float) { this.gain = gain }
    }

    private fun setup(): Pair<TestPlayer, FakeHost> {
        val player = TestPlayer(listOf(mediaItem("http://host/old.flac")))
        player.playWhenReady = true
        player.playbackState = Player.STATE_READY
        return player to FakeHost(player)
    }

    private fun controller(host: FakeHost) = DlnaTransportController(
        host = host,
        teardownGraceMs = 600L,
        now = { host.now },
        itemFactory = { uri, _ -> mediaItem(uri) },
    )

    @Test fun stationChangeDuringUsbTeardownCancelsOldDeferredPlay() {
        val (player, host) = setup()
        val dlna = controller(host)
        dlna.setUri("http://host/a.flac", "<meta/>", metadata)
        assertTrue(host.calls.contains("stop:dlnaSetAVTransportURI"))
        assertTrue(player.calls.contains("pause"))
        assertEquals("http://host/a.flac", player.items.single().mediaId)

        dlna.play()
        assertEquals(600L, host.scheduled.single().first)
        val oldPlay = host.scheduled.single().second

        host.now = 100L
        dlna.setUri("http://host/b.flac", "<meta/>", metadata)
        assertEquals("http://host/b.flac", player.items.single().mediaId)
        dlna.play()
        assertEquals(500L, host.scheduled.single().first)
        val newPlay = host.scheduled.single().second

        oldPlay()
        assertFalse(player.calls.contains("prepare"))
        newPlay()
        assertTrue(player.calls.contains("prepare"))
        assertTrue(player.calls.contains("play"))
    }

    @Test fun dlnaStopBlocksScheduledPlay() {
        val (_, host) = setup()
        val dlna = controller(host)
        dlna.setUri("http://host/a.flac", "<meta/>", metadata)
        dlna.play()
        val scheduled = host.scheduled.single().second
        dlna.stop()
        scheduled()
        assertFalse(host.player.calls.contains("prepare"))
        assertFalse(host.player.calls.contains("play"))
    }

    @Test fun gaplessNextAndSameStreamMetadataUpdate() {
        val (player, host) = setup()
        val dlna = controller(host)
        dlna.setUri("http://host/a.flac", "<meta/>", metadata)
        dlna.setNextUri("http://host/b.flac", "", DlnaTrackMetadata(title = "Next"))
        assertEquals(listOf("http://host/a.flac", "http://host/b.flac"), player.items.map { it.mediaId })
        val snapshot = dlna.snapshot()
        assertEquals("http://host/b.flac", snapshot.nextUri)

        dlna.setNextUri("http://host/a.flac", "", DlnaTrackMetadata(title = "Live title"))
        assertEquals("Live title", player.items.first().mediaMetadata.title?.toString())
        assertEquals("http://host/b.flac", dlna.snapshot().nextUri)

        dlna.clearNextUri()
        assertEquals(listOf("http://host/a.flac"), player.items.map { it.mediaId })
        assertEquals("", dlna.snapshot().nextUri)
    }

    @Test fun fixedUsbVolumeRejectsIntermediateLevels() {
        val (_, host) = setup()
        host.fixedVolume = true
        val dlna = controller(host)
        dlna.setVolume(0)
        assertEquals(0f, host.gain, 0f)
        dlna.setMute(false)
        val fault = runCatching { dlna.setVolume(35) }.exceptionOrNull()
        assertTrue(fault is DlnaProtocol.DlnaFault)
        assertEquals(501, (fault as DlnaProtocol.DlnaFault).code)
        dlna.setVolume(100)
        assertEquals(1f, host.gain, 0f)
    }
}
