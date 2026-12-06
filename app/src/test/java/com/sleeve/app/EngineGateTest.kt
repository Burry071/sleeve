package com.sleeve.app

import com.sleeve.app.util.EngineGate
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A yt-dlp swap must never overlap a running yt-dlp, including one that starts
 * after the updater has already looked at the task map.
 */
class EngineGateTest {
    private val wait = 5L

    @Test
    fun `a swap is refused while engine work is running`() {
        val gate = EngineGate()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker =
            thread {
                gate.use {
                    inside.countDown()
                    release.await(wait, TimeUnit.SECONDS)
                }
            }
        assertTrue(inside.await(wait, TimeUnit.SECONDS))
        assertEquals(1, gate.activeUsers)
        assertNull(gate.trySwap { "swapped" })
        release.countDown()
        worker.join(5_000)
        assertEquals(0, gate.activeUsers)
        assertEquals("swapped", gate.trySwap { "swapped" })
    }

    @Test
    fun `engine work that starts mid-swap waits until the swap ends`() {
        val gate = EngineGate()
        val log = Collections.synchronizedList(mutableListOf<String>())
        val swapping = CountDownLatch(1)
        val finishSwap = CountDownLatch(1)
        val swapper =
            thread {
                gate.trySwap {
                    log += "swap-start"
                    swapping.countDown()
                    finishSwap.await(wait, TimeUnit.SECONDS)
                    log += "swap-end"
                }
            }
        assertTrue(swapping.await(wait, TimeUnit.SECONDS))
        assertTrue(gate.isSwapping)
        val download = thread { gate.use { log += "download" } }
        // The download is parked on the gate, not running against a half-swapped binary.
        Thread.sleep(150)
        assertEquals(listOf("swap-start"), log.toList())
        finishSwap.countDown()
        swapper.join(5_000)
        download.join(5_000)
        assertEquals(listOf("swap-start", "swap-end", "download"), log.toList())
        assertFalse(gate.isSwapping)
    }

    @Test
    fun `engine calls run side by side`() {
        val gate = EngineGate()
        val both = CountDownLatch(2)
        val release = CountDownLatch(1)
        val workers =
            List(2) {
                thread {
                    gate.use {
                        both.countDown()
                        release.await(wait, TimeUnit.SECONDS)
                    }
                }
            }
        assertTrue("two engine calls must not serialize", both.await(wait, TimeUnit.SECONDS))
        assertEquals(2, gate.activeUsers)
        release.countDown()
        workers.forEach { it.join(5_000) }
        assertEquals(0, gate.activeUsers)
    }

    @Test
    fun `a failing engine call releases the gate`() {
        val gate = EngineGate()
        runCatching { gate.use { error("boom") } }
        assertEquals(0, gate.activeUsers)
        assertEquals("ok", gate.trySwap { "ok" })
    }

    @Test
    fun `a failing swap releases the gate`() {
        val gate = EngineGate()
        runCatching { gate.trySwap<String> { error("boom") } }
        assertFalse(gate.isSwapping)
        assertEquals("ok", gate.use { "ok" })
    }

    @Test
    fun `start-up swap waits for the gate instead of giving up`() {
        val gate = EngineGate()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker =
            thread {
                gate.use {
                    inside.countDown()
                    release.await(wait, TimeUnit.SECONDS)
                }
            }
        assertTrue(inside.await(wait, TimeUnit.SECONDS))
        var ran = false
        val swapper = thread { gate.swap { ran = true } }
        Thread.sleep(150)
        assertFalse(ran)
        release.countDown()
        worker.join(5_000)
        swapper.join(5_000)
        assertTrue(ran)
    }
}
