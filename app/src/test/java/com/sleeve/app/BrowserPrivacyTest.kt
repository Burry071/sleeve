package com.sleeve.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The README promises no telemetry and no data collection. These pin the parts
 * of that promise that live in code: WebView metrics stay off, the browser
 * grants no permission, and logcat never gets a full media URL.
 */
class BrowserPrivacyTest {
    private val root: File by lazy {
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    }

    private fun source(path: String): String = File(root, path).readText()

    @Test
    fun `webview usage metrics are opted out`() {
        val manifest = source("AndroidManifest.xml")
        val application = manifest.substringAfter("<application").substringBefore("</application>")
        val meta = application.substringAfter("android.webkit.WebView.MetricsOptOut", "")
        assertTrue("MetricsOptOut meta-data is missing", meta.isNotEmpty())
        assertTrue(meta.substringBefore("/>").contains("android:value=\"true\""))
    }

    @Test
    fun `the browser grants no permission and has no js bridge`() {
        val browser = File(root, "java/com/sleeve/app/ui/page/browser")
        for (file in browser.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val text = file.readText()
            assertTrue(file.name, ".grant(" !in text)
            assertTrue(file.name, "addJavascriptInterface" !in text)
        }
        val page = source("java/com/sleeve/app/ui/page/browser/SniffBrowserPage.kt")
        val handler = page.substringAfter("override fun onPermissionRequest(").substringBefore("override fun ")
        assertTrue(handler, "request.deny()" in handler)
    }

    @Test
    fun `logs never print a full media or page url`() {
        val urlish = Regex("""Log\.[diwev]\([^\n]*\$\{?(manifestUrl|url|item\.url|candidate|task\.url|referer)\b""")
        val bad = mutableListOf<String>()
        for (file in File(root, "java").walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val text = file.readText()
            for (match in urlish.findAll(text)) {
                bad += "${file.name}:${text.substring(0, match.range.first).count { it == '\n' } + 1}"
            }
            if ("request.buildCommand()) Log." in text) bad += "${file.name}: logs the yt-dlp command line"
        }
        assertEquals("these log lines print a URL: $bad", emptyList<String>(), bad)
    }
}
