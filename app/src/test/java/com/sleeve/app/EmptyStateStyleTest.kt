package com.sleeve.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmptyStateStyleTest {
    private val page =
        downloadsPageSource()

    @Test
    fun `every empty downloads tab uses the one empty state`() {
        val block = page.substringAfter("when (emptyState) {").substringBefore("null -> Unit")
        val kinds = Regex("EmptyStateKind\\.\\w+ ->").findAll(block).count()
        val uses = Regex("\\bEmptyState\\(").findAll(block).count()
        assertEquals(com.sleeve.app.ui.page.downloadv2.EmptyStateKind.entries.size, kinds)
        assertEquals(kinds, uses)
    }

    @Test
    fun `the old one-off placeholder is gone`() {
        val chrome = File("src/main/java/com/sleeve/app/ui/page/downloadv2/DownloadPageChrome.kt").readText()
        assertTrue(!chrome.contains("fun DownloadQueuePlaceholder"))
    }
}
