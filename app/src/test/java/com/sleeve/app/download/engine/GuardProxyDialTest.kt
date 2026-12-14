package com.sleeve.app.download.engine

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardProxyDialTest {
    private val v6a = InetAddress.getByName("2606:4700::1")
    private val v6b = InetAddress.getByName("2606:4700::2")
    private val v4a = InetAddress.getByName("93.184.216.34")
    private val v4b = InetAddress.getByName("93.184.216.35")

    @Test
    fun `families alternate and the last good family goes first`() {
        val all = listOf(v6a, v6b, v4a, v4b)
        assertEquals(listOf(v4a, v6a, v4b, v6b), GuardProxy.dialOrder(all, ipv4Only = false, preferV4 = true))
        assertEquals(listOf(v6a, v4a, v6b, v4b), GuardProxy.dialOrder(all, ipv4Only = false, preferV4 = false))
    }

    @Test
    fun `ipv4 only never dials v6 and never adds an address`() {
        assertEquals(listOf(v4a, v4b), GuardProxy.dialOrder(listOf(v6a, v4a, v4b), ipv4Only = true, preferV4 = false))
        val order = GuardProxy.dialOrder(listOf(v6a, v4a), ipv4Only = false, preferV4 = true)
        assertTrue(order.toSet() == setOf(v6a, v4a))
    }

    @Test
    fun `the whole dial stays under yt-dlp's 5 second socket timeout`() {
        assertTrue(GuardProxy.CONNECT_BUDGET_MS < 5_000)
        // Two addresses split the budget; a dead first one leaves time for the second.
        val first = GuardProxy.attemptTimeoutMs(GuardProxy.CONNECT_BUDGET_MS, 2)!!
        assertEquals(2_000, first)
        assertEquals(2_000, GuardProxy.attemptTimeoutMs(GuardProxy.CONNECT_BUDGET_MS - first, 1))
        assertNull(GuardProxy.attemptTimeoutMs(500, 1))
        // Under the 2 s floor there is no point dialing: a slow link would fail anyway.
        assertNull(GuardProxy.attemptTimeoutMs(1_000, 4))
    }
}
