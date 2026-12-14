package com.sleeve.app

import com.sleeve.app.util.BooleanPreferenceDefaults
import com.sleeve.app.util.GHOST_HTTP
import com.sleeve.app.util.NM3U8_ENGINE
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedAdvancedTest {
    private val network =
        File("src/main/java/com/sleeve/app/ui/page/settings/network/NetworkPreferences.kt").readText()

    @Test
    fun `advanced sits right under the speed choice and holds the engines and parts`() {
        val speed = network.indexOf("R.string.download_speed")
        val advanced = network.indexOf("R.string.speed_advanced")
        val general = network.indexOf("R.string.general_settings")
        assertTrue(speed in 0 until advanced)
        assertTrue(advanced < general)
        val section = network.substring(advanced, general)
        listOf("R.string.ghost_engine", "R.string.nm3u8_engine", "R.string.aria2", "R.string.concurrent_download")
            .forEach { assertTrue(it, section.contains(it)) }
    }

    @Test
    fun `engine switches are live only in fast`() {
        val section =
            network.substring(network.indexOf("R.string.speed_advanced"), network.indexOf("R.string.general_settings"))
        assertEquals(3, Regex("enabled = speedMode == SpeedMode.Fast").findAll(section).count())
    }

    @Test
    fun `each engine has its own switch, on by default`() {
        assertEquals(true, BooleanPreferenceDefaults[GHOST_HTTP])
        assertEquals(true, BooleanPreferenceDefaults[NM3U8_ENGINE])
        val nm3u8 = File("src/main/java/com/sleeve/app/download/engine/Nm3u8TransferEngine.kt").readText()
        assertTrue(nm3u8.contains("!job.settings.nm3u8Enabled"))
        val ghost = File("src/main/java/com/sleeve/app/download/engine/GhostHttpTransferEngine.kt").readText()
        assertTrue(ghost.contains("job.settings.ghostEnabled"))
    }
}
