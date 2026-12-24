package com.sleeve.app.download.engine

import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.sourceOf
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class QuickJsRuntimeOptionTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("qjs-option").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private val qjsPath: String
        get() = "/data/app/com.sleeve.app/lib/arm64/libqjs.so"

    private fun executableBinary(): File =
        File(dir, JsEngineProbe.BINARY_NAME).apply {
            writeText("binary")
            setExecutable(true)
        }

    private val nonReadyProbes: List<Pair<String, JsEngineProbe>>
        get() =
            listOf(
                "not bundled" to JsEngineProbe({ File(dir, "missing.so") }),
                "not executable" to
                    JsEngineProbe({ executableBinary() }, { throw java.io.IOException("noexec") }),
                "timed out" to JsEngineProbe({ executableBinary() }, { QjsRun("", null) }),
                "non-zero exit" to JsEngineProbe({ executableBinary() }, { QjsRun("error", 1) }),
                "bad banner" to JsEngineProbe({ executableBinary() }, { QjsRun("no banner", 0) }),
            )

    @Test
    fun `qjsPath returns the executable path only when the probe is Ready`() {
        val binary = executableBinary()
        val ready = JsEngineProbe({ binary }, { QjsRun("QuickJS-ng version 0.19.0\n", 0) })
        assertEquals(JsRuntimeStatus.Ready, ready.status())
        assertEquals(binary.absolutePath, ready.qjsPath())

        for ((label, probe) in nonReadyProbes) {
            val actual = probe.status()
            assertTrue("test setup expected a non-Ready status for $label, got $actual", actual != JsRuntimeStatus.Ready)
            assertNull("qjsPath must be null for $label", probe.qjsPath())
        }
    }

    @Test
    fun `qjsPath runs the probe at most once per probe instance`() {
        var runs = 0
        val binary = executableBinary()
        val probe = JsEngineProbe({ binary }) { runs++; QjsRun("QuickJS-ng version 0.19.0\n", 0) }
        assertEquals(binary.absolutePath, probe.qjsPath())
        assertEquals(binary.absolutePath, probe.qjsPath())
        assertEquals(1, runs)
    }

    @Test
    fun `applyQuickJsRuntime adds quickjs path once and is idempotent`() {
        val command =
            YoutubeDLRequest("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
                .applyQuickJsRuntime(qjsPath)
                .applyQuickJsRuntime(qjsPath)
                .buildCommand()

        assertEquals(1, command.count { it == "--js-runtimes" })
        val index = command.indexOf("--js-runtimes")
        assertTrue(index >= 0)
        assertEquals("quickjs:$qjsPath", command[index + 1])
    }

    @Test
    fun `applyQuickJsRuntime never overrides or duplicates an existing js-runtimes flag`() {
        val command =
            YoutubeDLRequest("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
                .addOption("--js-runtimes", "deno")
                .applyQuickJsRuntime(qjsPath)
                .buildCommand()

        assertEquals(1, command.count { it == "--js-runtimes" })
        val index = command.indexOf("--js-runtimes")
        assertEquals("deno", command[index + 1])
    }

    @Test
    fun `applyQuickJsRuntime omits the flag when path is null or blank`() {
        val nullPath =
            YoutubeDLRequest("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
                .applyQuickJsRuntime(null)
                .buildCommand()
        val blankPath =
            YoutubeDLRequest("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
                .applyQuickJsRuntime("  ")
                .buildCommand()

        assertFalse("--js-runtimes" in nullPath)
        assertFalse("--js-runtimes" in blankPath)
    }

    @Test
    fun `YtDlpExtractor builders pass the flag only when a Ready path is given`() {
        val prefs = DownloadPreferencesFactory.EMPTY
        val url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"

        val infoWithJs =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = url,
                    clients = null,
                    playlistIndex = null,
                    preferences = prefs,
                    customUserAgentEnabled = false,
                    applyCookies = { this },
                    quickJsPath = qjsPath,
                )
                .buildCommand()
        assertEquals(1, infoWithJs.count { it == "--js-runtimes" })
        assertEquals("quickjs:$qjsPath", infoWithJs[infoWithJs.indexOf("--js-runtimes") + 1])

        val infoWithoutJs =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = url,
                    clients = null,
                    playlistIndex = null,
                    preferences = prefs,
                    customUserAgentEnabled = false,
                    applyCookies = { this },
                )
                .buildCommand()
        assertFalse("--js-runtimes" in infoWithoutJs)

        val playlistWithJs =
            YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                    playlistURL = url,
                    preferences = prefs,
                    customUserAgentEnabled = false,
                    applyCookies = { this },
                    quickJsPath = qjsPath,
                )
                .buildCommand()
        assertEquals(1, playlistWithJs.count { it == "--js-runtimes" })
        assertEquals("quickjs:$qjsPath", playlistWithJs[playlistWithJs.indexOf("--js-runtimes") + 1])

        val playlistWithoutJs =
            YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                    playlistURL = url,
                    preferences = prefs,
                    customUserAgentEnabled = false,
                    applyCookies = { this },
                )
                .buildCommand()
        assertFalse("--js-runtimes" in playlistWithoutJs)
    }

    @Test
    fun `production callers resolve the path through JsEngineProbe qjsPath`() {
        val extractor = sourceOf("download/engine/YtDlpExtractor.kt")
        val transfer = sourceOf("download/engine/YtDlpTransferEngine.kt")

        assertEquals(3, Regex("quickJsPath = JsEngineProbe\\.qjsPath\\(App\\.context\\)").findAll(extractor).count())
        assertTrue(
            transfer.contains(".applyQuickJsRuntime(JsEngineProbe.qjsPath(context))"),
        )
    }
}
