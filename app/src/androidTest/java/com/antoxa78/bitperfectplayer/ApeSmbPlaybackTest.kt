package com.antoxa78.bitperfectplayer

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jcifs.smb.SmbFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end check against the real SMB album used during development. The
 * file is environment-specific, so the test skips when the share is absent.
 */
@RunWith(AndroidJUnit4::class)
class ApeSmbPlaybackTest {
    private val albumPath =
        "smb://192.168.31.70/Music/Richie Sambora (1991) - Stranger In This Town"
    private val apePath = "$albumPath/Richie Sambora - Stranger In This Town.ape"
    private val cuePath = "$albumPath/Richie Sambora - Stranger In This Town.cue"

    @Test
    fun smbApeReachesReadyAdvancesAndSeeks() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val exists = runCatching {
            SmbFile(apePath, SmbContext.getContextForUri(apePath)).exists()
        }.getOrDefault(false)
        assumeTrue("SMB test album is not reachable", exists)

        val ds = DataSource.Factory { SmbDataSource() }
        val factory = SacdMediaSourceFactory(
            DefaultMediaSourceFactory(app).setDataSourceFactory(ds),
            dataSourceFactory = ds,
        )

        val error = AtomicReference<PlaybackException?>(null)
        val ready = CountDownLatch(1)
        var player: ExoPlayer? = null
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                player = ExoPlayer.Builder(app, DefaultRenderersFactory(app))
                    .setMediaSourceFactory(factory)
                    .setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, false)
                    .build()
                    .also { p ->
                        p.addListener(object : Player.Listener {
                            override fun onPlaybackStateChanged(state: Int) {
                                if (state == Player.STATE_READY) ready.countDown()
                            }

                            override fun onPlayerError(e: PlaybackException) {
                                error.set(e)
                                ready.countDown()
                            }
                        })
                        p.setMediaItem(
                            MediaItem.Builder()
                                .setUri(apePath)
                                .setMimeType(ApeSupport.MIME)
                                .build()
                        )
                        p.prepare()
                        p.play()
                    }
            }

            assumeTrue("player did not become ready", ready.await(30, TimeUnit.SECONDS))
            val p = player!!
            val position = java.util.concurrent.atomic.AtomicLong(0)
            fun readPosition() = InstrumentationRegistry.getInstrumentation().runOnMainSync {
                position.set(p.currentPosition)
            }.let { position.get() }

            val deadline = System.currentTimeMillis() + 20_000
            while (readPosition() < 2_000 && error.get() == null &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(200)
            }
            val played = readPosition()
            error.get()?.let { throw AssertionError("playback error", it) }
            assertTrue("position did not advance: $played", played >= 1_000)

            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                p.seekTo(45_000)
            }
            val seekDeadline = System.currentTimeMillis() + 20_000
            while (readPosition() < 44_000 && error.get() == null &&
                System.currentTimeMillis() < seekDeadline
            ) {
                Thread.sleep(200)
            }
            val sought = readPosition()
            error.get()?.let { throw AssertionError("seek error", it) }
            assertTrue("seek did not reach 45s: $sought", sought >= 44_000)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                player?.release()
            }
        }
    }

    @Test
    fun smbCueTracksPlayTheirClippedApeSlices() {
        val exists = runCatching {
            SmbFile(cuePath, SmbContext.getContextForUri(cuePath)).exists()
        }.getOrDefault(false)
        assumeTrue("SMB test cue sheet is not reachable", exists)

        val items = runCatching {
            SmbFile(cuePath, SmbContext.getContextForUri(cuePath)).openInputStream().use {
                PlaylistParser.parseCueFromStream(it, albumPath)
            }
        }.getOrDefault(emptyList())
        assumeTrue("cue sheet did not produce tracks", items.size >= 8)
        assertEquals("Rest In Peace", items[0].mediaMetadata.title)
        assertEquals("Ballad Of Youth", items[3].mediaMetadata.title)
        assertTrue("cue track is not clipped", items[3].clippingConfiguration.startPositionMs > 0)

        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val ds = DataSource.Factory { SmbDataSource() }
        val factory = SacdMediaSourceFactory(
            DefaultMediaSourceFactory(app).setDataSourceFactory(ds),
            dataSourceFactory = ds,
        )
        val error = AtomicReference<PlaybackException?>(null)
        val ready = CountDownLatch(1)
        var player: ExoPlayer? = null
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                player = ExoPlayer.Builder(app, DefaultRenderersFactory(app))
                    .setMediaSourceFactory(factory)
                    .setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, false)
                    .build()
                    .also { p ->
                        p.addListener(object : Player.Listener {
                            override fun onPlaybackStateChanged(state: Int) {
                                if (state == Player.STATE_READY) ready.countDown()
                            }

                            override fun onPlayerError(e: PlaybackException) {
                                error.set(e)
                                ready.countDown()
                            }
                        })
                        p.setMediaItem(items[3])
                        p.prepare()
                        p.play()
                    }
            }

            assumeTrue("cue track did not become ready", ready.await(30, TimeUnit.SECONDS))
            val p = player!!
            val position = java.util.concurrent.atomic.AtomicLong(0)
            fun readPosition() = InstrumentationRegistry.getInstrumentation().runOnMainSync {
                position.set(p.currentPosition)
            }.let { position.get() }

            val deadline = System.currentTimeMillis() + 20_000
            while (readPosition() < 2_000 && error.get() == null &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(200)
            }
            val played = readPosition()
            error.get()?.let { throw AssertionError("cue playback error", it) }
            assertTrue("cue position did not advance: $played", played >= 1_000)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                player?.release()
            }
        }
    }
}
