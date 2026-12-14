package com.sleeve.app

import com.sleeve.app.util.SpeedMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedModeTest {
    @Test
    fun `a fresh install gets fast`() {
        assertEquals(SpeedMode.Fast, SpeedMode.resolve(saved = "", ghostSaved = null))
    }

    @Test
    fun `someone who turned the old engine toggle off keeps yt-dlp only`() {
        assertEquals(SpeedMode.Compatible, SpeedMode.resolve(saved = "", ghostSaved = false))
        assertEquals(SpeedMode.Fast, SpeedMode.resolve(saved = "", ghostSaved = true))
    }

    @Test
    fun `a saved choice wins over the old toggle`() {
        assertEquals(SpeedMode.Fast, SpeedMode.resolve(saved = "Fast", ghostSaved = false))
        assertEquals(SpeedMode.Compatible, SpeedMode.resolve(saved = "Compatible", ghostSaved = true))
        assertEquals(SpeedMode.Fast, SpeedMode.resolve(saved = "junk", ghostSaved = null))
    }

    @Test
    fun `fast uses fewer parts on weak phones and metered networks`() {
        assertEquals(8, SpeedMode.fastParts(lowRam = false, metered = false))
        assertEquals(4, SpeedMode.fastParts(lowRam = true, metered = false))
        assertEquals(4, SpeedMode.fastParts(lowRam = false, metered = true))
    }

    @Test
    fun `the engine switch follows the speed mode, not a separate toggle`() {
        val engine = File("src/main/java/com/sleeve/app/download/engine/TransferEngine.kt").readText()
        assertTrue(engine.contains("engineEnabled = SpeedMode.current() == SpeedMode.Fast"))
        val network =
            File("src/main/java/com/sleeve/app/ui/page/settings/network/NetworkPreferences.kt")
                .readText()
        // Ghost now has its own per-engine switch under Advanced; the old master
        // toggle (GHOST_ENGINE) must never be written from settings again.
        assertFalse(network.contains("GHOST_ENGINE"))
        assertTrue(network.contains("R.string.speed_fast"))
    }
}
