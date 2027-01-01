package com.antoxa78.bitperfectplayer

import org.junit.Assert.assertEquals
import org.junit.Test

class DirectPlaybackHeadTest {
    @Test fun extendsUnsignedHeadAcrossWrapAndRebasesAfterFlush() {
        val head = DirectPlaybackHead()
        head.reset(0xfffffff0)
        assertEquals(15, head.frames(0xffffffff))
        assertEquals(17, head.frames(1))
        head.reset(42)
        assertEquals(1, head.frames(43))
    }

    @Test fun stoppedDrainNeedsNoFurtherHardwarePosition() {
        val head = DirectPlaybackHead()
        head.stop(100, 5000)
        assertEquals(100, head.drainedFrames(5000, 48000, 200))
        assertEquals(148, head.drainedFrames(5001, 48000, 200))
        assertEquals(200, head.drainedFrames(5003, 48000, 200))
    }
}
