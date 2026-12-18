package com.decent.usbaudio.media3

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class UsbStreamingThreadTest {
    @Test(timeout = 5000) fun seekClearsOldBuffersAndWaitsForTheActiveWrite() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val events = mutableListOf<String>()
        val writer = UsbStreamingThread(
            writeFloat = {
                entered.countDown()
                release.await()
                events.add("float")
            },
            writeRaw = { bytes, _ -> events.add("raw ${bytes.first()}") },
            flushNative = { events.add("flush") },
            finishNative = { events.add("end"); drained.countDown() }
        )
        writer.start()
        try {
            assertTrue(writer.enqueue(floatArrayOf(1f)))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(0, writer.queueSize())
            assertTrue(writer.hasPendingData())
            writer.pauseStreaming()
            assertTrue(writer.enqueueRaw(byteArrayOf(2), 2))
            writer.finish()
            val seeking = Thread { writer.flushStream() }.apply { start() }
            release.countDown()
            seeking.join()
            assertFalse(writer.hasPendingData())
            assertTrue(writer.enqueueRaw(byteArrayOf(3), 2))
            writer.finish()
            writer.finish()
            writer.resumeStreaming()
            assertTrue(drained.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            writer.stop()
        }
        assertEquals(listOf("float", "flush", "raw 3", "end"), events)
    }

    @Test(timeout = 5000) fun finalNativeDrainCountsAsPendingUntilItReturns() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = UsbStreamingThread({}, { _, _ -> }, {}, {
            entered.countDown()
            release.await()
        })
        writer.start()
        try {
            writer.finish()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(writer.hasPendingData())
        } finally {
            release.countDown()
            writer.stop()
        }
        assertFalse(writer.hasPendingData())
    }
}
