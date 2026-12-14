package com.sleeve.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmptyStateEverywhereTest {
    @Test
    fun `browser and library use the shared empty state`() {
        val browser = File("src/main/java/com/sleeve/app/ui/page/browser/SniffBrowserPage.kt").readText()
        val overlay = browser.substringAfter("private fun BrowserEmptyOverlay(").substringBefore("private const val")
        assertTrue(overlay.contains("EmptyState("))
        // Ad block toggle and the DRM note stay on the start screen.
        assertTrue(overlay.contains("onToggleAdBlock"))
        assertTrue(overlay.contains("R.string.browser_non_drm_note"))
        val library = File("src/main/java/com/sleeve/app/ui/page/videolist/VideoListPage.kt").readText()
        assertTrue(library.contains("EmptyState("))
        assertFalse(library.contains("seal_mascot"))
    }
}
