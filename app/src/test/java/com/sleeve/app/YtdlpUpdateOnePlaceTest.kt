package com.sleeve.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YtdlpUpdateOnePlaceTest {
    private val pages = File("src/main/java/com/sleeve/app/ui/page")

    @Test
    fun `only one screen runs the yt-dlp update`() {
        val runners =
            pages.walkTopDown()
                .filter { it.extension == "kt" }
                .filter { it.readText().contains("YtdlpUpdateChannelDialog(onDismissRequest") }
                .map { it.name }
                .toList()
        assertEquals(listOf("GeneralDownloadPreferences.kt"), runners)
    }

    @Test
    fun `troubleshooting points to the update instead of running it`() {
        val page =
            File(pages, "settings/troubleshooting/TroubleshootingPage.kt").readText()
        assertFalse(page.contains("UpdateUtil"))
        assertTrue(page.contains("onNavigateTo(Route.GENERAL_DOWNLOAD_PREFERENCES)"))
    }
}
