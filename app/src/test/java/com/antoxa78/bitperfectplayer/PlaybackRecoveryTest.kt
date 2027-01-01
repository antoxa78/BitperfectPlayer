package com.antoxa78.bitperfectplayer

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRecoveryTest {
    private var now = 0L
    private val tasks = mutableMapOf<Runnable, Long>()
    private val delays = PlaybackDelays(
        post = { task, delay -> tasks[task] = now + delay },
        remove = { tasks.remove(it) },
    )
    private val engine = PlaybackRecoveryEngine(delays)
    private val ioCode = PlaybackException.ERROR_CODE_IO_UNSPECIFIED

    @Test fun cancelRemovesRetryAndResetsBudget() {
        var prepares = 0
        assertTrue(engine.scheduleNetworkRetry(
            "http", ioCode, null, now, autoReconnect = true, live = true,
            stillCurrent = { true }, prepare = { prepares++ },
        ))
        assertEquals(1, engine.attempts)
        assertTrue(engine.reconnecting(playWhenReady = true, isPlaying = false))
        val stale = tasks.keys.single()
        engine.cancel()
        assertTrue(tasks.isEmpty())
        assertEquals(0, engine.attempts)
        assertFalse(engine.reconnecting(true, false))
        stale.run()
        assertEquals(0, prepares)
    }

    @Test fun staleStationGuardPreventsDeferredPrepare() {
        var current = false
        var prepares = 0
        engine.schedule(
            delayMs = 500,
            live = true,
            stillCurrent = { current },
            prepare = { prepares++ },
        )
        val first = tasks.keys.single()
        first.run()
        tasks.remove(first)
        assertEquals(0, prepares)
        current = true
        engine.schedule(0, live = false, stillCurrent = { current }, prepare = { prepares++ })
        tasks.keys.single().run()
        assertEquals(1, prepares)
    }

    @Test fun nextRetryUsesBackoffAndDisableCancelsIt() {
        engine.scheduleNetworkRetry(
            "smb", ioCode, null, now, true, false,
            stillCurrent = { true }, prepare = {},
        )
        assertEquals(2_000L, tasks.values.single())
        engine.scheduleNetworkRetry(
            "smb", ioCode, null, now, true, false,
            stillCurrent = { true }, prepare = {},
        )
        assertEquals(4_000L, tasks.values.single())
        engine.disableNetworkRecovery()
        assertTrue(tasks.isEmpty())
        assertEquals(0, engine.attempts)
        assertFalse(engine.active)
    }

    @Test fun dopRecoveryDoesNotConsumeNetworkBudget() {
        var prepared = false
        engine.scheduleDopRecovery(stillCurrent = { true }, prepare = { prepared = true })
        assertFalse(engine.active)
        assertEquals(0, engine.attempts)
        assertEquals(0L, tasks.values.single())
        tasks.keys.single().run()
        assertTrue(prepared)
    }
}
