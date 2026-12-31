package com.sleeve.app.download

import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Error
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks consecutive bot-check and rate-limit failures per playlist batch and
 * trips once [threshold] tracks hit a wall without an intervening completion.
 *
 * Single-item downloads (`batchId == null`) and other failures are ignored so
 * unrelated errors or transient 404s never pause a playlist.
 */
internal class BatchCircuitBreaker(
    private val threshold: Int = DEFAULT_THRESHOLD,
) {
    private val lock = Any()
    private val streaks = ConcurrentHashMap<String, Int>()
    private val tripped = ConcurrentHashMap.newKeySet<String>()

    fun recordCompleted(batchId: String?) {
        if (batchId == null) return
        synchronized(lock) {
            streaks[batchId] = 0
        }
    }

    /**
     * Records a failure on [batchId]. Only [ErrorReason.BOT_CHECK] and
     * [ErrorReason.RATE_LIMIT] count toward the circuit breaker; all other
     * failure reasons are ignored.
     */
    fun recordFailure(batchId: String?, reason: ErrorReason?): Boolean {
        if (reason != ErrorReason.BOT_CHECK && reason != ErrorReason.RATE_LIMIT) return false
        return recordBotCheck(batchId)
    }

    /**
     * Increments the consecutive bot-check streak for [batchId] and returns `true`
     * exactly once when the streak reaches [threshold].
     */
    fun recordBotCheck(batchId: String?): Boolean {
        if (batchId == null) return false
        synchronized(lock) {
            if (batchId in tripped) return false
            val next = (streaks[batchId] ?: 0) + 1
            streaks[batchId] = next
            if (next >= threshold) {
                tripped += batchId
                return true
            }
            return false
        }
    }

    fun isTripped(batchId: String?): Boolean = batchId != null && batchId in tripped

    fun currentStreak(batchId: String?): Int = if (batchId == null) 0 else streaks[batchId] ?: 0

    fun reset(batchId: String?) {
        if (batchId == null) return
        synchronized(lock) {
            streaks.remove(batchId)
            tripped.remove(batchId)
        }
    }

    companion object {
        const val DEFAULT_THRESHOLD = 3
    }
}

/**
 * True when [batchId] was paused by the bot-check circuit breaker (either live in
 * [trippedBatches] or restored with at least [threshold] bot-check or rate-limit
 * rows and paused tracks remaining).
 */
internal fun isBotCheckPausedBatch(
    batchId: String,
    trippedBatches: Set<String>,
    entries: List<Pair<Task, Task.State>>,
    threshold: Int = BatchCircuitBreaker.DEFAULT_THRESHOLD,
): Boolean {
    val summary = BatchOps.summary(entries)
    val hasPaused = entries.any { (it.second.downloadState as? Canceled)?.paused == true }
    if (batchId in trippedBatches && (hasPaused || summary.failed > 0)) return true
    if (summary.unfinished != 0 || !hasPaused) return false
    val breakerErrors =
        entries.count { (it.second.downloadState as? Error)?.reason?.let { reason ->
                    reason == ErrorReason.BOT_CHECK || reason == ErrorReason.RATE_LIMIT
                } == true }
    return breakerErrors >= threshold
}
