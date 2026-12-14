package com.sleeve.app

/**
 * Pairs each foreground service start with its stop.
 *
 * Android 12+ kills the app with ForegroundServiceDidNotStartInTimeException
 * when a service started that way is stopped before it calls
 * startForeground(). Quick download starts the service as the sheet opens, so
 * a fast failure or a closed sheet could ask for the stop first. A stop that
 * arrives before the service is promoted is held here and carried out by the
 * service right after its startForeground() call.
 *
 * Each start gets a generation number that the service hands back, so the
 * onDestroy of an old instance cannot clear a start that came after it.
 */
internal class ForegroundStartGate {
    private var started = false
    private var promoted = false
    private var stopPending = false
    private var generation = 0L

    /** The latest start; passed to the service with the start intent. */
    @get:Synchronized
    val currentGeneration: Long
        get() = generation

    /** True when the caller should start the foreground service now. */
    @Synchronized
    fun beginStart(): Boolean {
        if (started) {
            // A new task arrived before a held stop ran: keep the service.
            stopPending = false
            return false
        }
        started = true
        promoted = false
        stopPending = false
        generation++
        return true
    }

    /** True when the caller may call stopService() now. */
    @Synchronized
    fun requestStop(): Boolean {
        if (!started) return false
        if (!promoted) {
            stopPending = true
            return false
        }
        reset()
        return true
    }

    /**
     * The service called startForeground(). True means a stop was held while
     * it was starting and the service should stop itself now.
     */
    @Synchronized
    fun onPromoted(startGeneration: Long? = null): Boolean {
        if (!started || isStale(startGeneration)) return false
        promoted = true
        if (!stopPending) return false
        reset()
        return true
    }

    /** The service stopped, could not be promoted, or the start call threw. */
    @Synchronized
    fun onStopped(startGeneration: Long? = null) {
        if (isStale(startGeneration)) return
        reset()
    }

    private fun isStale(startGeneration: Long?): Boolean =
        startGeneration != null && startGeneration != generation

    @get:Synchronized
    val isStarted: Boolean
        get() = started

    private fun reset() {
        started = false
        promoted = false
        stopPending = false
    }
}
