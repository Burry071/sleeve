package com.sleeve.app.util

import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Keeps an engine swap and a running yt-dlp process apart.
 *
 * yt-dlp is a zipapp that Python reads lazily, so deleting or replacing it while
 * a process runs breaks that process. Every call into the engine takes the
 * shared side of this gate for its whole duration; a swap takes the exclusive
 * side. A check of the live task map before the swap is not enough on its own:
 * a download can start in the gap between the check and the swap.
 *
 * - [use] runs engine work. Any number run at once; each waits while a swap is
 *   in progress.
 * - [trySwap] runs a swap only if no engine work is running, and reports `null`
 *   instead of waiting, so the updater never queues behind a long download.
 * - [swap] waits for the exclusive side. Start-up uses it, before any download.
 *
 * Lock ownership is per thread, so each block must start and finish on one
 * thread. They are plain blocking calls, which is how the engine already runs.
 */
internal class EngineGate {
    private val lock = ReentrantReadWriteLock()

    /** Engine calls currently inside [use]. */
    val activeUsers: Int
        get() = lock.readLockCount

    val isSwapping: Boolean
        get() = lock.isWriteLocked

    fun <T> use(block: () -> T): T {
        lock.readLock().lockInterruptibly()
        try {
            return block()
        } finally {
            lock.readLock().unlock()
        }
    }

    /** Runs [block] exclusively, or returns null at once if engine work is running. */
    fun <T : Any> trySwap(block: () -> T): T? {
        if (!lock.writeLock().tryLock()) return null
        try {
            return block()
        } finally {
            lock.writeLock().unlock()
        }
    }

    fun <T> swap(block: () -> T): T {
        lock.writeLock().lockInterruptibly()
        try {
            return block()
        } finally {
            lock.writeLock().unlock()
        }
    }
}

/** The process-wide gate every yt-dlp call and every yt-dlp swap goes through. */
internal val ytdlpEngineGate = EngineGate()
