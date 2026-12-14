package com.sleeve.app.download.engine

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardProxyBudgetTest {
    /** Plays the dial loop's arithmetic with every attempt timing out. */
    private fun attempts(addresses: Int): List<Int> {
        var remaining = GuardProxy.CONNECT_BUDGET_MS
        val out = mutableListOf<Int>()
        for (i in 0 until addresses) {
            val t = GuardProxy.attemptTimeoutMs(remaining, addresses - i) ?: break
            out += t
            remaining -= t
        }
        return out
    }

    @Test
    fun `every attempt gets at least two seconds, even with many addresses`() {
        for (n in 1..8) {
            val tries = attempts(n)
            assertTrue("n=$n", tries.isNotEmpty())
            assertTrue("n=$n $tries", tries.all { it >= 2_000 })
            assertTrue("n=$n $tries", tries.sum() <= GuardProxy.CONNECT_BUDGET_MS)
        }
    }

    @Test
    fun `the whole dial stays under yt-dlp's socket timeout`() {
        assertTrue(GuardProxy.CONNECT_BUDGET_MS < 5_000)
        assertTrue(attempts(6).size >= 2)
        assertNull(GuardProxy.attemptTimeoutMs(1_999, 1))
    }
}
