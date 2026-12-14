package com.sleeve.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceFilesTest {
    @Test
    fun `source text reads the same whatever line endings the checkout uses`() {
        val text = sourceOf("download/DownloaderV2.kt", "util/YtdlpSelfUpdate.kt")
        assertFalse(text.contains('\r'))
        assertTrue(text.contains("\n"))
    }
}
