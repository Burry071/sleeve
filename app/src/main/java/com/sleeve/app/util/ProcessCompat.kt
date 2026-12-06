package com.sleeve.app.util

import android.os.Build
import java.util.concurrent.TimeUnit

/**
 * Process helpers that stay safe on API 24–25 where [Process.isAlive],
 * [Process.destroyForcibly], and timed [Process.waitFor] do not exist.
 *
 * JVM unit tests report [Build.VERSION.SDK_INT] as 0; treat that like a modern
 * API level so Robolectric-free process tests exercise the real JDK methods.
 */
internal object ProcessCompat {
    private val hasApi26ProcessApis: Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0

    fun isAlive(process: Process): Boolean =
        if (hasApi26ProcessApis) {
            process.isAlive
        } else {
            try {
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

    fun waitFor(process: Process, timeout: Long, unit: TimeUnit): Boolean {
        if (hasApi26ProcessApis) {
            return process.waitFor(timeout, unit)
        }
        val deadlineNs = System.nanoTime() + unit.toNanos(timeout)
        while (System.nanoTime() < deadlineNs) {
            try {
                process.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                try {
                    Thread.sleep(20L)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return try {
            process.exitValue()
            true
        } catch (_: IllegalThreadStateException) {
            false
        }
    }
}
