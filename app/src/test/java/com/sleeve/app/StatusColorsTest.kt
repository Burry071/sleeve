package com.sleeve.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusColorsTest {
    private val dir = File("src/main/java/com/sleeve/app/ui/page/downloadv2")

    @Test
    fun `download screens take status colors from the shared tones`() {
        dir.listFiles { f -> f.extension == "kt" }!!.forEach { f ->
            val text = f.readText()
            assertFalse(f.name, text.contains("GreenTonalPalettes"))
            assertFalse(f.name, text.contains("Color.Green"))
            assertFalse(f.name, Regex("Color\\(0xFF[0-9A-Fa-f]{6}\\)").containsMatchIn(text))
        }
    }

    @Test
    fun `done is teal, skipped is amber, failed is the error role`() {
        val tones = File("src/main/java/com/sleeve/app/ui/theme/StatusColors.kt").readText()
        assertTrue(tones.contains("TealPalettes = Color(DEFAULT_SEED_COLOR)"))
        assertTrue(tones.contains("AmberPalettes = Color(0xFFFFA000)"))
        assertTrue(tones.contains("MaterialTheme.colorScheme.errorContainer"))
        val card = File(dir, "PlaylistBatchCard.kt").readText()
        assertTrue(card.contains("StatusTone.Skipped.container()"))
        val video = File(dir, "VideoCardV2.kt").readText()
        assertTrue(video.contains("StatusTone.Done.container()"))
    }
}
