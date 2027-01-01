package com.antoxa78.bitperfectplayer

import org.junit.Assert.*
import org.junit.Test

class PlaybackDelaysTest {
    private var now = 0L
    private val usb = UsbTeardown(600) { now }
    private val tasks = mutableMapOf<Runnable, Long>()
    private val delays = PlaybackDelays(
        post = { task, delay -> tasks[task] = now + delay },
        remove = { tasks.remove(it) }
    )

    @Test fun pauseStoppingSynchronouslyStillRequiresTheFullUsbWait() {
        var playing = true
        usb.release(playing) {
            playing = false
            now += 30
        }
        assertFalse(playing)
        assertEquals(600L, usb.remainingMs())
        now += 200
        usb.release(playing) {} // second URI while the old output is already idle
        assertEquals(400L, usb.remainingMs())
        now += 450
        assertEquals(0L, usb.remainingMs())
    }

    @Test fun androidOutputNeedsNoUsbWait() {
        usb.release(false) {}
        assertEquals(0L, usb.remainingMs())
    }

    @Test fun stopCancelsRetryEvenIfItWasAlreadyDequeued() {
        var starts = 0
        delays.schedule(5000) { starts++ }
        val retry = tasks.keys.single()
        delays.cancel()
        assertTrue(tasks.isEmpty())
        retry.run()
        assertEquals(0, starts)
        assertFalse(delays.hasPending)
    }

    @Test fun replacingDeferredPlayOnlyStartsLatestRequest() {
        val started = mutableListOf<String>()
        delays.schedule(600, dlna = true) { started.add("old") }
        val old = tasks.keys.single()
        now = 200
        delays.schedule(400, dlna = true) { started.add("new") }
        old.run()
        assertTrue(delays.waitingForDlnaPlay)
        assertEquals(600L, tasks.values.single())
        tasks.keys.single().run()
        assertEquals(listOf("new"), started)
        assertFalse(delays.waitingForDlnaPlay)
    }

    @Test fun stopCancelsDeferredPlayWithoutErasingTeardownDeadline() {
        usb.release(true) {}
        delays.schedule(usb.remainingMs(), dlna = true) { fail("unexpected play") }
        now = 150
        delays.cancel()
        assertFalse(delays.waitingForDlnaPlay)
        assertTrue(tasks.isEmpty())
        assertEquals(450L, usb.remainingMs())
    }
}
