package com.sleeve.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android 12+ can refuse a foreground start or promotion at any time. A refusal
 * must never crash the app or leave a started service behind without its badge.
 * Source scans, because services can't run in a JVM test.
 */
class ForegroundServiceGuardTest {
    private val root: File by lazy {
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    }

    private fun source(path: String): String = File(root, path).readText()

    private val sources: List<File> by lazy {
        File(root, "java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    /** Lines of [call] that have no try or runCatching in the [window] chars before them. */
    private fun unguarded(call: Regex, window: Int): Pair<Int, List<String>> {
        var sites = 0
        val bad = mutableListOf<String>()
        for (file in sources) {
            val text = file.readText()
            for (match in call.findAll(text)) {
                val line = text.substring(0, match.range.first).lines().last()
                if (line.trimStart().startsWith("//") || line.trimStart().startsWith("*")) continue
                sites++
                val before = text.substring(maxOf(0, match.range.first - window), match.range.first)
                if ("try {" !in before && "runCatching" !in before) {
                    bad += "${file.name}:${text.substring(0, match.range.first).count { it == '\n' } + 1}"
                }
            }
        }
        return sites to bad
    }

    @Test
    fun `every startForegroundService call is guarded`() {
        val (sites, bad) = unguarded(Regex("""\bstartForegroundService\("""), window = 160)
        // App.startService, AppUpdateManager.startDownload, NotificationActionReceiver.
        assertTrue("the scan found only $sites call sites", sites >= 3)
        assertEquals("unguarded startForegroundService: $bad", emptyList<String>(), bad)
    }

    @Test
    fun `every startForeground call is guarded`() {
        val (sites, bad) = unguarded(Regex("""(?<![.\w])startForeground\("""), window = 400)
        assertTrue("the scan found only $sites call sites", sites >= 3)
        assertEquals("unguarded startForeground: $bad", emptyList<String>(), bad)
    }

    @Test
    fun `a refused download badge stops the started service`() {
        val text = source("java/com/sleeve/app/DownloadService.kt")
        val start = text.substringAfter("override fun onStartCommand(").substringBefore("override fun onBind(")
        val refused = start.substringAfter("if (!enterForeground()) {").substringBefore("}")
        assertTrue(refused, "stopSelf(startId)" in refused)
        assertTrue(refused, "return START_NOT_STICKY" in refused)
        assertTrue(refused, "App.onDownloadServiceStopped()" in refused)
        // Started mode is only claimed after the badge is up.
        assertTrue(start.indexOf("isStartedMode = true") > start.indexOf("if (!enterForeground())"))
        val bind = text.substringAfter("override fun onBind(").substringBefore("override fun ")
        assertTrue("onBind must not promote", "enterForeground()" !in bind && "startForeground(" !in bind)
    }

    @Test
    fun `both special use services declare their subtype for Play`() {
        val manifest = source("AndroidManifest.xml")
        for (service in listOf(".DownloadService", ".UpdateDownloadService")) {
            val block = manifest.substringAfter("android:name=\"$service\"").substringBefore("</service>")
            assertTrue(service, "android:foregroundServiceType=\"specialUse\"" in block)
            assertTrue(service, "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" in block)
        }
    }
}
