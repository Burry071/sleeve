package com.sleeve.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigureTogglesTest {
    private val chips =
        File("src/main/java/com/sleeve/app/ui/page/downloadv2/configure/AdditionalSettingsChips.kt")
            .readText()

    @Test
    fun `the sheet can embed cover art per download`() {
        assertTrue(chips.contains("preference.copy(embedThumbnail = !embedThumbnail)"))
        assertTrue(chips.contains("R.string.add_cover_art"))
    }

    @Test
    fun `the sheet can split by chapters per download`() {
        assertTrue(chips.contains("onSplitByChapterChange(!splitByChapter)"))
    }
}
