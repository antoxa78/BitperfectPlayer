package com.antoxa78.bitperfectplayer

/** AudioTrack reports a wrapping uint32 head and may reset it as soon as stop() is called. */
internal class DirectPlaybackHead {
    private var base = 0L
    private var previous = 0L
    private var wraps = 0L
    private var stopFrame = 0L
    private var stopTimeMs = 0L

    fun reset(raw: Long) {
        base = raw
        previous = raw
        wraps = 0L
    }

    fun frames(raw: Long): Long {
        if (previous - raw > 0x80000000L) wraps++
        previous = raw
        return raw + (wraps shl 32) - base
    }

    fun stop(frame: Long, nowMs: Long) {
        stopFrame = frame
        stopTimeMs = nowMs
    }

    fun drainedFrames(nowMs: Long, rate: Int, written: Long): Long =
        minOf(written, stopFrame + (nowMs - stopTimeMs) * rate / 1000)
}
