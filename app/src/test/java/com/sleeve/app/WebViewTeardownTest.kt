package com.sleeve.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Sniff & Grab WebView holds cookies and page state, so leaving the screen must stop it,
 * clear its history, pause it and destroy it. A WebView cannot be built on the JVM, so these
 * read the `onDispose` block of the browser page.
 */
class WebViewTeardownTest {
    private val steps =
        listOf(
            "webViewRef.value = null",
            "wv.stopLoading()",
            "wv.loadUrl(\"about:blank\")",
            "wv.clearHistory()",
            "wv.onPause()",
            "wv.removeAllViews()",
            "wv.destroy()",
        )

    private fun disposeBlock(source: String): String {
        val start = source.indexOf("onDispose {")
        require(start >= 0) { "no onDispose block" }
        var depth = 0
        for (i in source.indexOf('{', start) until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(start, i + 1)
            }
        }
        error("unbalanced onDispose block")
    }

    /** Steps missing from [block], or listed out of the required order. */
    private fun problems(block: String): List<String> {
        val found = mutableListOf<String>()
        var cursor = -1
        for (step in steps) {
            val at = block.indexOf(step)
            when {
                at < 0 -> found += "missing $step"
                at < cursor -> found += "out of order $step"
                else -> cursor = at
            }
        }
        return found
    }

    private val real = disposeBlock(sourceOf("ui/page/browser/SniffBrowserPage.kt"))

    @Test
    fun `leaving the browser stops, clears, pauses and destroys the web view in order`() {
        assertEquals(emptyList<String>(), problems(real))
    }

    @Test
    fun `leaving the browser also drops the captured auth headers and invalidates the page`() {
        assertTrue(real.contains("capturedAuthHeaders.clear()"))
        assertTrue(real.contains("pageGeneration.incrementAndGet()"))
    }

    @Test
    fun `the page-wide timer switch is not used because it would freeze the next browser`() {
        assertTrue(!real.contains("pauseTimers()"))
    }

    @Test
    fun `the check notices a teardown that skips a step`() {
        for (step in steps.drop(1)) {
            val broken = real.replace(step, "// removed")
            assertTrue("$step was not noticed", problems(broken).any { it.contains(step) })
        }
    }

    @Test
    fun `the check notices a teardown that destroys before it clears`() {
        val swapped =
            real.replace("wv.clearHistory()", "wv.TMP()")
                .replace("wv.destroy()", "wv.clearHistory()")
                .replace("wv.TMP()", "wv.destroy()")
        assertTrue(problems(swapped).isNotEmpty())
    }
}
