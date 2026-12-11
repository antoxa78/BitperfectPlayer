package com.decent.usbaudio.media3

import android.util.Log
import com.decent.usbaudio.UsbAudioStream
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dedicated thread for USB audio streaming, decoupled from ExoPlayer's
 * render thread.
 *
 * Supports two buffer types:
 * - [FloatBuffer]: float PCM from FFmpeg (MP3, AAC, FLAC via float path)
 * - [RawBuffer]: raw integer PCM from libFLAC (zero float, true bit-perfect)
 *
 */
class UsbStreamingThread internal constructor(
    private val writeFloat: (FloatArray) -> Unit,
    private val writeRaw: (ByteArray, Int) -> Unit,
    private val flushNative: () -> Unit,
    private val finishNative: () -> Unit
) {
    constructor(stream: UsbAudioStream) : this(stream::write, stream::writeRaw, stream::flush, stream::finish)


    companion object {
        private const val TAG = "UsbStreamingThread"
        private const val QUEUE_CAPACITY = 128
        /** Recycled PCM arrays kept per type. The producer is throttled at
         *  UsbAudioSink.QUEUE_BACKPRESSURE_THRESHOLD (16) queued buffers, so this
         *  covers the steady state with room to spare. */
        private const val POOL_MAX = 24
    }

    // ── Buffer pool ─────────────────────────────────────────────────
    // Every ExoPlayer buffer used to be copied into a freshly allocated array,
    // i.e. a steady stream of garbage on the audio path. Arrays are now handed
    // back after the (copying) native write and reused. ExoPlayer's buffer size
    // is constant for a given format, so exact-size matches are the norm; an
    // array of another size is simply dropped.
    private val floatPool = ConcurrentLinkedQueue<FloatArray>()
    private val floatPoolCount = AtomicInteger(0)
    private val bytePool = ConcurrentLinkedQueue<ByteArray>()
    private val bytePoolCount = AtomicInteger(0)

    /** A float array of exactly [size] elements, recycled when possible. */
    fun obtainFloatArray(size: Int): FloatArray {
        while (true) {
            val a = floatPool.poll() ?: return FloatArray(size)
            floatPoolCount.decrementAndGet()
            if (a.size == size) return a
        }
    }

    /** A byte array of exactly [size] bytes, recycled when possible. */
    fun obtainByteArray(size: Int): ByteArray {
        while (true) {
            val a = bytePool.poll() ?: return ByteArray(size)
            bytePoolCount.decrementAndGet()
            if (a.size == size) return a
        }
    }

    private fun recycle(a: FloatArray) {
        if (floatPoolCount.incrementAndGet() <= POOL_MAX) floatPool.offer(a)
        else floatPoolCount.decrementAndGet()
    }

    private fun recycle(a: ByteArray) {
        if (bytePoolCount.incrementAndGet() <= POOL_MAX) bytePool.offer(a)
        else bytePoolCount.decrementAndGet()
    }

    /** Sealed class for type-safe audio buffer queueing. */
    private sealed class AudioBuffer {
        object End : AudioBuffer()
        class FloatBuffer(val data: FloatArray) : AudioBuffer()
        class RawBuffer(val data: ByteArray, val encoding: Int) : AudioBuffer()
    }

    private val audioQueue = ArrayDeque<AudioBuffer>()
    private val queueLock = Object()
    private val writeLock = Any()
    private var running = false
    private var paused = false
    private var writing = false
    private var endQueued = false
    private var thread: Thread? = null

    fun start() {
        synchronized(queueLock) { running = true }
        thread = Thread({
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (e: Exception) {
                Log.w(TAG, "Could not raise USB streaming thread priority: ${e.message}")
            }
            runWriter()
        }, "UsbStreamingThread").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    private fun runWriter() {
        while (true) {
            synchronized(queueLock) {
                while (running && (paused || audioQueue.isEmpty())) queueLock.wait()
                if (!running) return
            }
            // Claim the buffer *inside* the write/flush lock. A seek either waits
            // for this write or clears the buffer before the writer can claim it.
            synchronized(writeLock) {
                val buf = synchronized(queueLock) {
                    if (!running || paused) null else audioQueue.pollFirst()?.also { writing = true }
                } ?: return@synchronized
                try {
                    when (buf) {
                        is AudioBuffer.FloatBuffer -> { writeFloat(buf.data); recycle(buf.data) }
                        is AudioBuffer.RawBuffer -> { writeRaw(buf.data, buf.encoding); recycle(buf.data) }
                        AudioBuffer.End -> finishNative()
                    }
                } finally {
                    synchronized(queueLock) { writing = false }
                }
            }
        }
    }

    private fun offer(buf: AudioBuffer): Boolean = synchronized(queueLock) {
        if (!running || audioQueue.size >= QUEUE_CAPACITY) return false
        audioQueue.addLast(buf)
        endQueued = false
        queueLock.notifyAll()
        true
    }

    fun enqueue(floatBuf: FloatArray): Boolean {
        if (offer(AudioBuffer.FloatBuffer(floatBuf))) return true
        recycle(floatBuf)
        return false
    }

    fun enqueueRaw(rawBytes: ByteArray, encoding: Int): Boolean {
        if (offer(AudioBuffer.RawBuffer(rawBytes, encoding))) return true
        recycle(rawBytes)
        return false
    }

    fun finish() = synchronized(queueLock) {
        if (running && !endQueued) {
            audioQueue.addLast(AudioBuffer.End)
            endQueued = true
            queueLock.notifyAll()
        }
    }

    fun pauseStreaming() { synchronized(queueLock) { paused = true } }
    fun resumeStreaming() { synchronized(queueLock) { paused = false; queueLock.notifyAll() } }

    fun hasPendingData(): Boolean = synchronized(queueLock) { writing || audioQueue.isNotEmpty() }
    fun queueSize(): Int = synchronized(queueLock) { audioQueue.size }

    private fun clearQueue() = synchronized(queueLock) { audioQueue.clear(); endQueued = false }

    fun flush() = synchronized(writeLock) { clearQueue() }

    fun flushStream() = synchronized(writeLock) {
        clearQueue()
        flushNative()
    }

    fun stop() {
        synchronized(queueLock) {
            running = false
            clearQueue()
            queueLock.notifyAll()
        }
        thread?.join()
        thread = null
    }
}
