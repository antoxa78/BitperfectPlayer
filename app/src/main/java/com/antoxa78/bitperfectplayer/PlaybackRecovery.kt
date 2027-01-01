package com.antoxa78.bitperfectplayer

/**
 * Coordinates deferred playback starts (network retries and DoP recovery).
 * Cancellation is owned by [PlaybackDelays], while [NetworkRecovery] holds the
 * retry budget/reconnect state. Kept free of Android player references so the
 * policy can be unit-tested deterministically.
 */
internal class PlaybackRecoveryEngine(
    private val delays: PlaybackDelays,
    private val network: NetworkRecovery = NetworkRecovery(),
) {
    var active: Boolean = false
        private set
    val attempts: Int get() = network.attempts
    val limit: Int get() = network.limit

    fun reconnecting(playWhenReady: Boolean, isPlaying: Boolean): Boolean =
        active && playWhenReady && !isPlaying

    fun onPlayingChanged(isPlaying: Boolean, now: Long) {
        network.playingChanged(isPlaying, now)
        if (isPlaying) active = false
    }

    fun onPlaybackReady() {
        active = false
    }

    /** Schedules a deferred prepare after a guard check; a newer schedule supersedes it. */
    fun schedule(
        delayMs: Long,
        live: Boolean,
        stillCurrent: () -> Boolean,
        prepare: (Boolean) -> Unit,
    ) {
        delays.schedule(delayMs) {
            if (stillCurrent()) prepare(live)
        }
    }

    /**
     * Applies network retry policy and schedules the next prepare when allowed.
     * Returns false when no retry was scheduled (caller should advance/reset).
     */
    fun scheduleNetworkRetry(
        scheme: String?,
        errorCode: Int,
        cause: Throwable?,
        now: Long,
        autoReconnect: Boolean,
        live: Boolean,
        stillCurrent: () -> Boolean,
        prepare: (Boolean) -> Unit,
    ): Boolean {
        val delayMs = if (autoReconnect) network.nextDelayMs(scheme, errorCode, cause, now) else null
        if (delayMs == null) {
            network.reset()
            active = false
            return false
        }
        active = true
        schedule(delayMs, live, stillCurrent, prepare)
        return true
    }

    fun scheduleDopRecovery(
        stillCurrent: () -> Boolean,
        prepare: (Boolean) -> Unit,
    ) {
        schedule(0L, live = false, stillCurrent = stillCurrent, prepare = prepare)
    }

    fun resetState() {
        network.reset()
        active = false
    }

    /** Cancels all pending delayed work and clears retry state. */
    fun cancel() {
        resetState()
        delays.cancel()
    }

    /** Disabling reconnect from settings only cancels network recovery, not a DLNA start. */
    fun disableNetworkRecovery() {
        if (active || network.attempts > 0) {
            resetState()
            if (!delays.waitingForDlnaPlay) delays.cancel()
        }
    }
}
