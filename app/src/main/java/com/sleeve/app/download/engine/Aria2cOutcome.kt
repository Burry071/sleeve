package com.sleeve.app.download.engine

import java.io.File

/** Reads what an aria2c run left behind when yt-dlp reports it failed. */
internal object Aria2cOutcome {

    private val EXIT_CODE_REGEX = Regex("""aria2c exited with code (\d+)""", RegexOption.IGNORE_CASE)
    private val DESTINATION_REGEX = Regex("""^\[download] Destination: (.+)$""")

    // aria2c's "HTTP response header was bad or unexpected".
    private const val EXIT_BAD_HTTP_RESPONSE = 22

    private fun partFileOf(destination: String) = File("$destination.part")

    private fun controlFileOf(partFile: File) = File(partFile.path + ".aria2")

    /** The file yt-dlp is about to write, from its "[download] Destination: " line. */
    fun destinationOf(line: String): String? =
        line.lineSequence()
            .map { it.trim() }
            .firstNotNullOfOrNull { DESTINATION_REGEX.find(it)?.groupValues?.get(1)?.trim() }
            ?.takeIf { it.isNotEmpty() }

    fun exitCode(failureMessage: String): Int? =
        EXIT_CODE_REGEX.find(failureMessage)?.groupValues?.get(1)?.toIntOrNull()

    /** True on aria2c exit 22 with a non-empty part and no aria2c control file, so every piece is written. */
    fun finishedDespiteExit(failureMessage: String, destination: String?): Boolean {
        if (destination == null) return false
        if (exitCode(failureMessage) != EXIT_BAD_HTTP_RESPONSE) return false
        val part = partFileOf(destination)
        return part.isFile && part.length() > 0L && !controlFileOf(part).exists()
    }

    /** Removes an unfinished aria2c part, whose holes yt-dlp's downloader would resume over. */
    fun clearUnfinished(destination: String?): Boolean {
        if (destination == null) return false
        val part = partFileOf(destination)
        val control = controlFileOf(part)
        if (!control.isFile) return false
        val removedPart = !part.exists() || part.delete()
        return control.delete() && removedPart
    }
}
