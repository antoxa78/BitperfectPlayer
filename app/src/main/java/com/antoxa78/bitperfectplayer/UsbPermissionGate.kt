package com.antoxa78.bitperfectplayer

import android.util.Log

/**
 * Main-thread state for an outstanding USB DAC permission request. Auto-resume
 * waits here until Android answers the dialog (grant, deny or timeout).
 */
internal object UsbPermissionGate {
    private const val TAG = "UsbPermissionGate"

    @Volatile var pending: Boolean = false
        private set
    private val waiters = mutableListOf<() -> Unit>()

    fun runWhenSettled(action: () -> Unit) {
        if (!pending) action() else waiters.add(action)
    }

    /** Returns false when a request is already outstanding. */
    fun begin(): Boolean {
        if (pending) return false
        pending = true
        return true
    }

    /** Ends the wait and returns queued actions without running them yet. */
    fun takeWaiters(): List<() -> Unit> {
        if (!pending) return emptyList()
        pending = false
        val out = waiters.toList()
        waiters.clear()
        return out
    }

    fun runWaiters(actions: List<() -> Unit>) {
        actions.forEach { waiter ->
            runCatching(waiter).onFailure { e ->
                Log.w(TAG, "USB permission waiter failed: ${e.message}")
            }
        }
    }

    fun settleAndRun() {
        runWaiters(takeWaiters())
    }

    /** Service teardown drops pending callbacks owned by its controllers. */
    fun clear() {
        pending = false
        waiters.clear()
    }
}
