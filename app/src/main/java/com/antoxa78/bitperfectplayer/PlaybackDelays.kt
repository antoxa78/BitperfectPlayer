package com.antoxa78.bitperfectplayer

/** Main-looper playback requests. A newer request supersedes any outstanding start. */
internal class PlaybackDelays(
    private val post: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
) {
    private var pending: Runnable? = null
    val hasPending get() = pending != null
    var waitingForDlnaPlay = false
        private set

    fun cancel() {
        pending?.let(remove)
        pending = null
        waitingForDlnaPlay = false
    }

    fun schedule(delayMs: Long, dlna: Boolean = false, start: () -> Unit) {
        cancel()
        val task = object : Runnable {
            override fun run() {
                if (pending !== this) return
                pending = null
                waitingForDlnaPlay = false
                start()
            }
        }
        pending = task
        waitingForDlnaPlay = dlna
        post(task, delayMs)
    }
}

/** A second URI or Stop during USB teardown must not shorten the hardware wait. */
internal class UsbTeardown(private val graceMs: Long, private val now: () -> Long) {
    private var readyAt = 0L

    fun release(activeUsb: Boolean, releaseOutput: () -> Unit) {
        // activeUsb is evaluated before pause can synchronously stop the player.
        releaseOutput()
        if (activeUsb) readyAt = now() + graceMs
    }

    fun remainingMs() = (readyAt - now()).coerceAtLeast(0L)
}
