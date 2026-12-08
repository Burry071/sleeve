package com.sleeve.app.download.engine

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** N_m3u8DL-RE sends each --header to every host it fetches, so it never gets credentials. */
class SessionCredentialScopeTest {

    private lateinit var previousResolver: HostAddressResolver

    @Before
    fun setUp() {
        previousResolver = SsrfDns.resolver
        SsrfDns.resolver = SsrfTestFixtures.publicOnlyResolver
        SessionHeaderVault.clearForTest()
    }

    @After
    fun tearDown() {
        SessionHeaderVault.clearForTest()
        SsrfDns.resolver = previousResolver
    }

    private val manifest = "https://cdn.example.com/hls/master.m3u8"

    @Test
    fun `a task with a cookie for the manifest host stays off N_m3u8DL-RE`() {
        SessionHeaderVault.put("t1", manifest, mapOf("Cookie" to "sid=1"))
        assertTrue(Nm3u8TransferEngine.holdsSessionCredentials("t1", manifest))

        SessionHeaderVault.put("t2", manifest, mapOf("Authorization" to "Bearer x"))
        assertTrue(Nm3u8TransferEngine.holdsSessionCredentials("t2", manifest))
    }

    @Test
    fun `a task without credentials can use N_m3u8DL-RE`() {
        assertFalse(Nm3u8TransferEngine.holdsSessionCredentials("none", manifest))
    }

    @Test
    fun `credentials captured for another host never reach this manifest`() {
        SessionHeaderVault.put("t3", "https://other.example.com/v", mapOf("Cookie" to "sid=1"))
        assertFalse(Nm3u8TransferEngine.holdsSessionCredentials("t3", manifest))
    }

    @Test
    fun `header args carry only referer and user agent when no session is passed`() {
        val args = Nm3u8TransferEngine.buildHeaderArgs("https://a.example/p", "UA/1")
        assertFalse(args.any { it.startsWith("Cookie") || it.startsWith("Authorization") })
    }
}
