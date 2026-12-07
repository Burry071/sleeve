package com.sleeve.app.download.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The "Download this page" offer runs the DNS-resolving SSRF check. On the
 * browser screen that used to happen on the UI thread, where Android refuses
 * DNS, so the chip never showed. [resolvePageOffer] moves the check to
 * Dispatchers.IO and drops results for a page the user already left.
 */
class BrowserPageOfferBackgroundTest {

    private val watch = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
    private lateinit var previousResolver: HostAddressResolver
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        previousResolver = SsrfDns.resolver
        SsrfDns.resolver = SsrfTestFixtures.publicOnlyResolver
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        SsrfDns.resolver = previousResolver
    }

    @Test
    fun `page offer dns check runs off the calling thread`() {
        val caller = Thread.currentThread()
        val dnsThread = AtomicReference<Thread>()
        SsrfDns.resolver =
            HostAddressResolver {
                dnsThread.compareAndSet(null, Thread.currentThread())
                listOf(SsrfTestFixtures.PUBLIC_V4)
            }
        val applied = AtomicReference<StreamCapture>()
        val done = CountDownLatch(1)
        val generation = AtomicLong(3L)

        scope.resolvePageOffer(3L, generation, watch) { page ->
            applied.set(page)
            done.countDown()
        }

        assertTrue("offer was not applied", done.await(10, TimeUnit.SECONDS))
        assertNotNull(dnsThread.get())
        assertFalse("DNS ran on the calling thread", dnsThread.get() === caller)
        assertEquals(StreamMediaKind.PAGE, applied.get()?.mediaKind)
    }

    @Test
    fun `offer for a page the user already left is dropped`() {
        val generation = AtomicLong(1L)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        SsrfDns.resolver =
            HostAddressResolver {
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                listOf(SsrfTestFixtures.PUBLIC_V4)
            }
        val applied = AtomicReference<StreamCapture>()

        val job = scope.resolvePageOffer(1L, generation, watch) { applied.set(it) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        generation.incrementAndGet()
        release.countDown()
        runBlocking { job.join() }

        assertNull(applied.get())
    }

    @Test
    fun `offer still needs the dns check to pass`() {
        SsrfDns.resolver =
            HostAddressResolver { listOf(java.net.InetAddress.getByName("10.1.2.3")) }
        val applied = AtomicReference<StreamCapture>()
        val job = scope.resolvePageOffer(0L, AtomicLong(0L), watch) { applied.set(it) }
        runBlocking { job.join() }
        assertNull(applied.get())
    }

    @Test
    fun `generation check matches only the same page`() {
        assertTrue(isCurrentBrowserPage(4L, 4L))
        assertFalse(isCurrentBrowserPage(4L, 5L))
    }
}
