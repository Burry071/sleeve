package com.sleeve.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundStartRaceTest {
    @Test
    fun `the old instance's late stop cannot clear a newer start`() {
        val gate = ForegroundStartGate()
        assertTrue(gate.beginStart())
        val first = gate.currentGeneration
        assertFalse(gate.onPromoted(first))
        // Queue drained: App stops the service, but its onDestroy has not run yet.
        assertTrue(gate.requestStop())
        // A new task starts a fresh instance before that.
        assertTrue(gate.beginStart())
        val second = gate.currentGeneration
        // The old instance's onDestroy arrives now.
        gate.onStopped(first)
        assertTrue(gate.isStarted)
        assertFalse(gate.onPromoted(second))
        // The new instance can still be stopped when its queue drains.
        assertTrue(gate.requestStop())
    }

    @Test
    fun `a stale promotion does not run a held stop for the new start`() {
        val gate = ForegroundStartGate()
        gate.beginStart()
        val first = gate.currentGeneration
        gate.onStopped(first)
        gate.beginStart()
        assertFalse(gate.requestStop())
        assertFalse(gate.onPromoted(first))
        assertTrue(gate.onPromoted(gate.currentGeneration))
    }

    @Test
    fun `two threads starting and stopping leave the gate consistent`() {
        val gate = ForegroundStartGate()
        val threads =
            List(8) { i ->
                Thread {
                    repeat(2_000) {
                        if (i % 2 == 0) {
                            if (gate.beginStart()) gate.onPromoted(gate.currentGeneration)
                        } else {
                            gate.requestStop()
                        }
                    }
                }
            }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        // Whatever the interleaving, one more stop after promotion always goes through.
        if (gate.beginStart()) gate.onPromoted(gate.currentGeneration)
        assertTrue(gate.requestStop() || !gate.isStarted)
    }
}
