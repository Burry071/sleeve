package com.sleeve.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundStartGateTest {

    @Test
    fun `stop before the service is promoted is held, never sent`() {
        val gate = ForegroundStartGate()
        assertTrue(gate.beginStart())
        // Quick download closed or failed before onStartCommand ran.
        assertFalse(gate.requestStop())
        // The service promotes itself and is told to stop right after.
        assertTrue(gate.onPromoted())
        assertFalse(gate.isStarted)
    }

    @Test
    fun `stop after promotion goes straight through`() {
        val gate = ForegroundStartGate()
        assertTrue(gate.beginStart())
        assertFalse(gate.onPromoted())
        assertTrue(gate.requestStop())
        assertFalse(gate.isStarted)
    }

    @Test
    fun `a new start cancels a held stop`() {
        val gate = ForegroundStartGate()
        assertTrue(gate.beginStart())
        assertFalse(gate.requestStop())
        assertFalse(gate.beginStart())
        assertFalse(gate.onPromoted())
        assertTrue(gate.isStarted)
    }

    @Test
    fun `failed start leaves nothing to stop`() {
        val gate = ForegroundStartGate()
        assertTrue(gate.beginStart())
        gate.onStopped()
        assertFalse(gate.requestStop())
        assertTrue(gate.beginStart())
    }

    @Test
    fun `repeated stops while starting send nothing`() {
        val gate = ForegroundStartGate()
        gate.beginStart()
        repeat(3) { assertFalse(gate.requestStop()) }
        assertTrue(gate.onPromoted())
        assertFalse(gate.requestStop())
    }

    @Test
    fun `every foreground start in the app goes through a gate or a service that promotes first`() {
        val root = File("src/main/java")
        val callers =
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { "ContextCompat.startForegroundService(" in it.readText() }
                .map { it.name }
                .toSortedSet()
        // App.kt goes through ForegroundStartGate. The other two start
        // UpdateDownloadService, which promotes itself before any stop path.
        assertEquals(
            sortedSetOf("App.kt", "AppUpdateManager.kt", "NotificationActionReceiver.kt"),
            callers,
        )
        val app = File(root, "com/sleeve/app/App.kt").readText()
        assertTrue(app.contains("foregroundGate.beginStart()"))
        assertTrue(app.contains("foregroundGate.requestStop()"))
        val service = File(root, "com/sleeve/app/DownloadService.kt").readText()
        val promote = service.indexOf("App.onDownloadServicePromoted(startGeneration)")
        val start = service.indexOf("startForeground(")
        assertTrue(start in 0 until promote)
    }
}
