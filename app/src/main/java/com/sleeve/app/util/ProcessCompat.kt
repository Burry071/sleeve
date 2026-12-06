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
    /**
     * When non-null, forces the legacy (pre-O) or modern API path for unit
     * tests. Production always leaves this null. Kept off the NewApi call
     * sites so lint still sees a direct SDK_INT guard.
     */
    @Volatile
    var useLegacyApisForTest: Boolean? = null

    fun isAlive(process: Process): Boolean {
        if (useLegacyApisForTest == true) {
            return legacyIsAlive(process)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
            process.isAlive
        } else {
            legacyIsAlive(process)
        }
    }

    fun destroyForcibly(process: Process) {
        if (useLegacyApisForTest == true) {
            process.destroy()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
            process.destroyForcibly()
        } else {
            process.destroy()
        }
    }

    /**
     * Returns true when the process has exited within [timeout].
     *
     * On interrupt, rethrows [InterruptedException] (after restoring the
     * interrupt flag) so callers like M4bExport can abort — matching
     * [Process.waitFor]'s API 26+ behavior. The old path must not swallow the
     * interrupt and spin until the process exits on its own.
     */
    @Throws(InterruptedException::class)
    fun waitFor(process: Process, timeout: Long, unit: TimeUnit): Boolean {
        if (useLegacyApisForTest == true) {
            return legacyWaitFor(process, timeout, unit)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
            process.waitFor(timeout, unit)
        } else {
            legacyWaitFor(process, timeout, unit)
        }
    }

    private fun legacyIsAlive(process: Process): Boolean =
        try {
            process.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }

    @Throws(InterruptedException::class)
    private fun legacyWaitFor(process: Process, timeout: Long, unit: TimeUnit): Boolean {
        val deadlineNs = System.nanoTime() + unit.toNanos(timeout)
        while (legacyIsAlive(process)) {
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) return false
            val sleepMs = minOf(50L, TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1L))
            try {
                Thread.sleep(sleepMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            }
        }
        return true
    }
}
