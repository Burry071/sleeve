package com.sleeve.app.util

import android.os.Build
import java.util.concurrent.TimeUnit

/**
 * Process helpers that stay safe on API 24–25 where [Process.isAlive],
 * [Process.destroyForcibly], and timed [Process.waitFor] do not exist.
 *
 * `SDK_INT == 0` is the JVM unit-test host (same pattern as Ghost's symlink
 * helper): those APIs exist on the desktop JRE, so use them there.
 */
internal object ProcessCompat {
    private val hasApi26ProcessApis: Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0

    fun isAlive(process: Process): Boolean {
        if (hasApi26ProcessApis) {
            return process.isAlive
        }
        return try {
            process.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    fun destroyForcibly(process: Process) {
        if (hasApi26ProcessApis) {
            process.destroyForcibly()
        } else {
            process.destroy()
        }
    }

    /** Returns true when the process has exited within [timeout]. */
    fun waitFor(process: Process, timeout: Long, unit: TimeUnit): Boolean {
        if (hasApi26ProcessApis) {
            return process.waitFor(timeout, unit)
        }
        val deadlineNs = System.nanoTime() + unit.toNanos(timeout)
        while (isAlive(process)) {
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) return false
            val sleepMs = minOf(50L, TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1L))
            try {
                Thread.sleep(sleepMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return !isAlive(process)
            }
        }
        return true
    }
}
