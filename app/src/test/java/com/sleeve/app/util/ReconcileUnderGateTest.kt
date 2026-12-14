package com.sleeve.app.util

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconcileUnderGateTest {
    @Test
    fun `the baseline check runs alone on the engine`() {
        val gate = EngineGate()
        var ranExclusive = false
        val version =
            reconcileUnderGate(
                gate = gate,
                reconcile = {
                    // Another thread cannot get onto the engine while this runs.
                    var other: Boolean? = true
                    Thread { other = gate.trySwap { true } }.apply { start() }.join()
                    ranExclusive = other == null
                    "2026.12.12"
                },
                fallback = { "stored" },
            )
        assertEquals("2026.12.12", version)
        assertTrue(ranExclusive)
    }

    @Test
    fun `a running download skips the check instead of swapping the binary under it`() {
        val gate = EngineGate()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val download = Thread { gate.use { inside.countDown(); release.await(5, TimeUnit.SECONDS) } }
        download.start()
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        var called = false
        val version = reconcileUnderGate(gate, reconcile = { called = true; "new" }, fallback = { "stored" })
        release.countDown()
        download.join()
        assertFalse(called)
        assertEquals("stored", version)
    }

    @Test
    fun `an unknown result falls back to the stored version`() {
        assertEquals("stored", reconcileUnderGate(EngineGate(), reconcile = { null }, fallback = { "stored" }))
    }
}
