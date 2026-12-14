package com.sleeve.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every key a settings screen writes must be read by something other than a settings screen. */
class SettingsTakeEffectTest {
    private val root = File("src/main/java/com/sleeve/app")
    private val settingsDir = "ui/page/settings/"

    // The naming dialog remembers the user's own template here so picking a preset doesn't lose
    // it; the template in use is OUTPUT_TEMPLATE.
    private val dialogMemory = setOf("CUSTOM_OUTPUT_TEMPLATE")

    private val writes =
        listOf(
            Regex("""updateValue\(\s*([A-Z][A-Z0-9_]+)\b"""),
            Regex("""\b([A-Z][A-Z0-9_]+)\.(?:updateBoolean|updateInt|updateString|updateLong|booleanState|intState|stringState)\b"""),
        )

    @Test
    fun everyToggleIsReadOutsideTheSettingsScreens() {
        val files = root.walkTopDown().filter { it.extension == "kt" }.toList()
        val settings = files.filter { it.relativeTo(root).invariantSeparatorsPath.startsWith(settingsDir) }
        val keys = settings.flatMap { f -> writes.flatMap { r -> r.findAll(f.readText()).map { it.groupValues[1] } } }.toSet()
        assertTrue("found no settings keys", keys.size > 20)
        val readers =
            files
                .filterNot { it in settings }
                .joinToString("\n") { f ->
                    f.readLines()
                        .filterNot { line ->
                            val t = line.trim()
                            t.startsWith("const val ") || t.startsWith("import ") || Regex("""^[A-Z][A-Z0-9_]+ to """).containsMatchIn(t)
                        }
                        .joinToString("\n")
                }
        val dead = (keys - dialogMemory).filterNot { Regex("""\b$it\b""").containsMatchIn(readers) }.sorted()
        assertTrue("settings that change nothing: $dead", dead.isEmpty())
    }
}
