package com.sleeve.app

import com.sleeve.app.util.NetworkPolicy
import com.sleeve.app.util.NetworkPolicy.NetworkFacts
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkMeteredTest {
    private val wifi =
        NetworkFacts(vpn = false, notMetered = true, wifiOrEthernet = true, internet = true, validated = true)
    private val cellular =
        NetworkFacts(vpn = false, notMetered = false, wifiOrEthernet = false, internet = true, validated = true)
    private val meteredWifi = wifi.copy(notMetered = false)

    // Android marks a VPN network metered unless the VPN app says otherwise.
    private val vpnMarkedMetered =
        NetworkFacts(vpn = true, notMetered = false, wifiOrEthernet = false, internet = true, validated = true)

    private fun metered(active: NetworkFacts?, vararg all: NetworkFacts) =
        NetworkPolicy.resolveMetered(active, all.toList())

    @Test
    fun `plain wifi is not metered and plain cellular is`() {
        assertFalse(metered(wifi, wifi))
        assertTrue(metered(cellular, cellular))
    }

    @Test
    fun `a vpn on wifi does not park downloads`() {
        assertFalse(metered(vpnMarkedMetered, vpnMarkedMetered, wifi, cellular))
    }

    @Test
    fun `a vpn on cellular still counts as metered`() {
        assertTrue(metered(vpnMarkedMetered, vpnMarkedMetered, cellular))
    }

    @Test
    fun `a wifi the user marked metered stays metered under a vpn`() {
        assertTrue(metered(vpnMarkedMetered, vpnMarkedMetered, meteredWifi, cellular))
    }

    @Test
    fun `no network fails open and a vpn with nothing under it keeps its own flag`() {
        assertFalse(metered(null))
        assertTrue(metered(vpnMarkedMetered, vpnMarkedMetered))
    }

    @Test
    fun `an offline wifi does not outrank a working cellular network`() {
        val deadWifi = wifi.copy(validated = false)
        assertTrue(metered(vpnMarkedMetered, vpnMarkedMetered, deadWifi, cellular))
    }
}
