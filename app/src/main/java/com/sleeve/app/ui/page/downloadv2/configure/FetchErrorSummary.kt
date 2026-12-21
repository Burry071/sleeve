package com.sleeve.app.ui.page.downloadv2.configure

import androidx.annotation.StringRes
import com.sleeve.app.R
import com.sleeve.app.util.DownloadErrorMessages

/** The one plain line the fetch-error sheet leads with. */
internal sealed interface FetchErrorSummary {
    data class Res(@StringRes val id: Int) : FetchErrorSummary

    data class Text(val message: String) : FetchErrorSummary
}

private const val PLAIN_LINE_LIMIT = 140

private val RAW_OUTPUT_MARKERS =
    listOf("://", "traceback", "exception", "error:", "yt_dlp", "yt-dlp", "\tat ")

/**
 * Cause first: a known failure family reads as its own sentence, a short plain message is kept
 * as written, and raw extractor output (URLs, tracebacks, stderr) never becomes the headline.
 */
internal fun summarizeFetchError(message: String, cause: String? = null): FetchErrorSummary {
    val raw = listOfNotNull(message, cause).joinToString("\n")
    DownloadErrorMessages.messageRes(DownloadErrorMessages.classify(raw))?.let {
        return FetchErrorSummary.Res(it)
    }
    val line = message.trim()
    val looksRaw = RAW_OUTPUT_MARKERS.any { line.contains(it, ignoreCase = true) }
    return if (line.isNotEmpty() && '\n' !in line && line.length <= PLAIN_LINE_LIMIT && !looksRaw) {
        FetchErrorSummary.Text(line)
    } else {
        FetchErrorSummary.Res(R.string.fetch_error_summary_generic)
    }
}
