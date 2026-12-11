package com.sleeve.app.download.engine

import java.net.InetAddress
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BrowserAddressInputTest {
    private lateinit var previousResolver: HostAddressResolver

    @Before
    fun setUp() {
        previousResolver = SsrfDns.resolver
        SsrfDns.resolver = SsrfTestFixtures.publicOnlyResolver
    }

    @After
    fun tearDown() {
        SsrfDns.resolver = previousResolver
    }

    @Test
    fun `hostname url resolving to a public address is accepted`() {
        assertEquals(
            "https://example.com",
            normalizeUserAddressInput("https://example.com"),
        )
    }

    @Test
    fun `trailing newline carriage return and tab are trimmed`() {
        for (suffix in listOf("\n", "\r\n", "\t", " \n")) {
            assertEquals(
                "suffix ${suffix.map { it.code }}",
                "https://example.com/watch?v=1",
                normalizeUserAddressInput("https://example.com/watch?v=1$suffix"),
            )
        }
        assertEquals("https://example.com", normalizeUserAddressInput("\n  example.com\r\n"))
    }

    @Test
    fun `embedded control characters are still rejected`() {
        val inputs =
            listOf(
                "https://exa\nmple.com",
                "https://example.com/a\tb",
                "https://example.com/\r\nX-Injected: 1",
                "https://example.com/\u0000",
                "\nhttps://example.com/\u007f",
            )
        for (input in inputs) {
            assertNull("must reject ${input.map { it.code }}", normalizeUserAddressInput(input))
        }
    }

    @Test
    fun `hostname resolving to private or loopback address is rejected`() {
        val private =
            listOf("127.0.0.1", "10.0.0.5", "192.168.1.1", "169.254.169.254", "::1").map {
                InetAddress.getByName(it)
            }
        for (address in private) {
            SsrfDns.resolver = HostAddressResolver { listOf(address) }
            assertNull(
                "must reject host resolving to $address",
                normalizeUserAddressInput("https://rebind.example.com/"),
            )
        }
    }

    @Test
    fun `hostname that fails to resolve is rejected`() {
        SsrfDns.resolver = HostAddressResolver { throw java.net.UnknownHostException("blocked") }
        assertNull(normalizeUserAddressInput("https://example.com"))
    }

    @Test
    fun `ui thread variant accepts public hostnames without resolving DNS`() {
        var lookups = 0
        SsrfDns.resolver = HostAddressResolver {
            lookups++
            throw java.net.UnknownHostException("must not be called")
        }
        assertTrue(isAllowedBrowserNavigationUrl("https://www.iana.org/domains/example", false))
        assertEquals(
            "https://example.com",
            normalizeUserAddressInput("https://example.com", resolveDns = false),
        )
        assertEquals(0, lookups)
    }

    @Test
    fun `ui thread variant still rejects literals local names schemes and control chars`() {
        val blocked =
            listOf(
                "http://127.0.0.1/",
                "http://10.0.0.5/x",
                "http://[::1]/",
                "http://169.254.169.254/latest",
                "http://localhost:8080/",
                "http://intranet/",
                "http://user@example.com/",
                "file:///etc/passwd",
                "javascript:alert(1)",
                "https://example.com/a\nb",
            )
        for (url in blocked) {
            assertFalse("must reject $url", isAllowedBrowserNavigationUrl(url, false))
        }
    }

    @Test
    fun `default variant still resolves DNS and rejects a private answer`() {
        SsrfDns.resolver = HostAddressResolver { listOf(InetAddress.getByName("10.0.0.5")) }
        assertFalse(isAllowedBrowserNavigationUrl("https://rebind.example.com/"))
    }
}