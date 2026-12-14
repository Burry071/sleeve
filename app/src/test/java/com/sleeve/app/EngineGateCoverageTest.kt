package com.sleeve.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A source scan, because the gate only protects the calls that use it and the
 * receiver-style `YoutubeDL.runCatching { execute(...) }` form has no
 * `getInstance()` to grep for. Any new yt-dlp run must sit inside
 * `ytdlpEngineGate.use`, and the only caller of the library's update must sit
 * inside `trySwap`.
 */
class EngineGateCoverageTest {
    private val sources: List<File> by lazy {
        val root =
            listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private fun violations(call: Regex, guard: String, window: Int): Pair<Int, List<String>> {
        var sites = 0
        val bad = mutableListOf<String>()
        for (file in sources) {
            val text = file.readText()
            for (match in call.findAll(text)) {
                sites++
                val before = text.substring(maxOf(0, match.range.first - window), match.range.first)
                if (guard !in before) {
                    val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                    bad += "${file.name}:$line"
                }
            }
        }
        return sites to bad
    }

    @Test
    fun `every yt-dlp execute runs inside the engine gate`() {
        val (sites, bad) =
            violations(Regex("""\bexecute\(\s*request"""), "ytdlpEngineGate.use", window = 400)
        // Playlist info, video info, the transfer engine and the custom command.
        assertTrue("the scan found only $sites execute sites", sites >= 4)
        assertEquals("ungated yt-dlp execute calls: $bad", emptyList<String>(), bad)
    }

    @Test
    fun `the update swaps yt-dlp only under the gate and never downloads under it`() {
        // The library updater deletes and downloads under one call, so it must not come back.
        assertEquals(emptyList<String>(), sources.filter { ".updateYoutubeDL(" in it.readText() }.map { it.name })
        val updater = sources.single { it.name == "YtdlpSelfUpdate.kt" }.readText()
        val swaps = Regex("""gate\.trySwap \{(.*?)\n {16}\}""", RegexOption.DOT_MATCHES_ALL).findAll(updater).toList()
        assertEquals(1, swaps.size)
        val body = swaps.single().groupValues[1]
        assertTrue("the swap must rename the staged file: $body", "staged.renameTo(binary)" in body)
        for (network in listOf("download(", "text(", "latest(", "sha256(")) {
            assertTrue("$network must run outside the gate", network !in body)
        }
        val update = sources.single { it.name == "UpdateUtil.kt" }.readText()
        assertTrue("ytdlpEngineGate.trySwap" !in update)
        assertTrue("YtdlpSelfUpdate(GithubReleaseSource, ytdlpEngineGate)" in update)
    }
}
