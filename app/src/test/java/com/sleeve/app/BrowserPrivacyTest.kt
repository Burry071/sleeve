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
            assertTrue(file.name, "addWebMessageListener" !in text)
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

    private fun mainKotlinFiles(): Sequence<File> =
        File(root, "java").walkTopDown().filter { it.isFile && it.extension == "kt" }

    /** Each `Log.x(...)` call with its line number, multi-line calls included. */
    private fun logCalls(text: String): List<Pair<Int, String>> {
        val calls = mutableListOf<Pair<Int, String>>()
        for (match in Regex("""\bLog\.[diwev]\(""").findAll(text)) {
            var depth = 0
            var end = match.range.last
            while (end < text.length) {
                when (text[end]) {
                    '(' -> depth++
                    ')' -> if (--depth == 0) break
                }
                end++
            }
            val line = text.substring(0, match.range.first).count { it == '\n' } + 1
            calls += line to text.substring(match.range.first, minOf(end + 1, text.length))
        }
        return calls
    }

    @Test
    fun `exception text reaches logs only through redactUrls`() {
        val exceptionText = Regex("""\.(message|localizedMessage)\b|stackTraceToString\(\)""")
        val bad = mutableListOf<String>()
        for (file in mainKotlinFiles()) {
            val text = file.readText()
            if ("printStackTrace()" in text) bad += "${file.name}: printStackTrace"
            for ((line, call) in logCalls(text)) {
                if (exceptionText.containsMatchIn(call) && "redactUrls(" !in call) bad += "${file.name}:$line"
            }
        }
        assertEquals("exception text logged without redactUrls: $bad", emptyList<String>(), bad)
    }

    @Test
    fun `logs never print a raw task id, which starts with the url`() {
        val rawId = Regex("""\$\{?(\w+\.)*(taskId|taskKey|task\.id)\b""")
        val bad = mutableListOf<String>()
        for (file in mainKotlinFiles()) {
            for ((line, call) in logCalls(file.readText())) {
                val withoutTags = call.replace(Regex("""taskIdForLog\([^)]*\)"""), "")
                if (rawId.containsMatchIn(withoutTags)) bad += "${file.name}:$line"
            }
        }
        assertEquals("these log lines print a raw task id: $bad", emptyList<String>(), bad)
    }

    @Test
    fun `the download finish log carries no title or path`() {
        val finish = source("java/com/sleeve/app/download/engine/DownloadFinishLine.kt")
        val pathValue = Regex("""\$\{?(path|filePath|absolutePath|it)\b(?!\.size)""")
        for ((line, call) in logCalls(finish)) {
            assertTrue("DownloadFinishLine.kt:$line $call", "fileName" !in call && "title" !in call.lowercase())
            assertTrue("DownloadFinishLine.kt:$line $call", !pathValue.containsMatchIn(call) && "absolutePath" !in call)
        }
    }
}
