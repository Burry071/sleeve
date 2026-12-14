package com.sleeve.app.download

/**
 * Limits progress writes to one per [intervalMs]. The finish is always written.
 */
internal class ProgressThrottle(
    private val intervalMs: Long = 250L,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var lastAt: Long? = null

    @Synchronized
    fun shouldEmit(progress: Float): Boolean {
        val now = clock()
        val last = lastAt
        if (progress >= 1f || last == null || now - last >= intervalMs) {
            lastAt = now
            return true
        }
        return false
    }
}
