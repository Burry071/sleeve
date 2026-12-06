package com.sleeve.app.util

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ProcessCompatTest {

    @Before
    fun clearInterrupt() {
        Thread.interrupted()
        ProcessCompat.useLegacyApisForTest = null
    }

    @After
    fun restore() {
        ProcessCompat.useLegacyApisForTest = null
        Thread.interrupted()
    }

    @Test
    fun `legacy waitFor rethrows InterruptedException instead of spinning`() {
        ProcessCompat.useLegacyApisForTest = true
        val latch = CountDownLatch(1)
        val proc = StubProcess(latch)
        Thread.currentThread().interrupt()
        try {
            ProcessCompat.waitFor(proc, 5, TimeUnit.SECONDS)
            fail("expected InterruptedException to abort like API 26+ waitFor(timeout)")
        } catch (_: InterruptedException) {
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue("process must still be alive after interrupt abort", proc.isAlive)
            assertFalse(proc.destroyed.get())
        } finally {
            latch.countDown()
        }
    }

    private class StubProcess(private val latch: CountDownLatch) : Process() {
        val destroyed = AtomicBoolean(false)
        private val alive = AtomicBoolean(true)

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            latch.await()
            alive.set(false)
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            val done = latch.await(timeout, unit)
            if (done) alive.set(false)
            return done
        }

        override fun exitValue(): Int {
            if (alive.get()) throw IllegalThreadStateException("alive")
            return 0
        }

        override fun destroy() {
            destroyed.set(true)
            alive.set(false)
            latch.countDown()
        }

        override fun destroyForcibly(): Process {
            destroy()
            return this
        }

        override fun isAlive(): Boolean = alive.get()
    }
}
