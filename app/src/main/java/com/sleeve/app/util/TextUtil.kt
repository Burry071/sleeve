package com.sleeve.app.util

import android.content.Context
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.core.text.isDigitsOnly
import com.sleeve.app.App
import com.sleeve.app.App.Companion.applicationScope
import com.sleeve.app.App.Companion.context
import com.sleeve.app.R
import com.sleeve.app.download.engine.StreamClassifier
import java.util.regex.Pattern
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Deprecated("Use extension functions of Context to show a toast")
object ToastUtil {
    fun makeToast(text: String) {
        Toast.makeText(context.applicationContext, text, Toast.LENGTH_SHORT).show()
    }

    fun makeToastSuspend(text: String) {
        applicationScope.launch(Dispatchers.Main) { makeToast(text) }
    }

    fun makeToast(stringId: Int) {
        Toast.makeText(context.applicationContext, context.getString(stringId), Toast.LENGTH_SHORT)
            .show()
    }
}

@MainThread
fun Context.makeToast(stringId: Int) {
    Toast.makeText(applicationContext, getString(stringId), Toast.LENGTH_SHORT).show()
}

@MainThread
fun Context.makeToast(message: String) {
    Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
}

private const val GIGA_BYTES = 1024f * 1024f * 1024f
private const val MEGA_BYTES = 1024f * 1024f

@Composable
fun Number?.toFileSizeText(): String {
    if (this == null) return stringResource(id = R.string.unknown)

    return this.toFloat().run {
        if (this > GIGA_BYTES) stringResource(R.string.filesize_gb).format(this / GIGA_BYTES)
        else stringResource(R.string.filesize_mb).format(this / MEGA_BYTES)
    }
}

/** Convert time in **seconds** to `hh:mm:ss` or `mm:ss` */
fun Int.toDurationText(): String =
    this.run {
        if (this > 3600) "%d:%02d:%02d".format(this / 3600, (this % 3600) / 60, this % 60)
        else "%02d:%02d".format(this / 60, this % 60)
    }

fun String.isNumberInRange(start: Int, end: Int): Boolean {
    return this.isNotEmpty() &&
        this.isDigitsOnly() &&
        this.length < 10 &&
        this.toInt() >= start &&
        this.toInt() <= end
}

// Case-insensitive scheme so shared text with `HTTPS://` is still a link.
// Parentheses are allowed inside the path because Wikipedia-style URLs carry
// them; trailing unbalanced ones are trimmed afterwards (sentence wrappers).
private const val URL_REGEX_PATTERN =
    "(?i)(http|https)://[\\w\\-_]+(\\.[\\w\\-_]+)+([\\w\\-+.,;@?^=%&:/~+#()]*[\\w\\-+@?^=%&/~+#()])?"

fun String.isNumberInRange(range: IntRange): Boolean = this.isNumberInRange(range.first, range.last)

fun ClosedFloatingPointRange<Float>.toIntRange() =
    IntRange(start.roundToInt(), endInclusive.roundToInt())

fun String?.toHttpsUrl(): String =
    this?.run { if (matches(Regex("^(http:).*"))) replaceFirst("http", "https") else this } ?: ""

/**
 * Entry-boundary scheme gate: true only for an explicit `http://` or `https://`
 * URL. Anything else an intent or a retry hands over (`ftp://`, `file://`,
 * `//host`, a bare host, `httpss://`) is ignored before a task exists, so
 * yt-dlp never sees a scheme the guard proxy does not carry.
 */
fun isHttpEntryUrl(url: String?): Boolean {
    val trimmed = url?.trim().orEmpty()
    // One URL per value: callers split multi-line text on newlines, so a line
    // break inside would let `https://a.example/\nftp://x` carry a second URL
    // past a check that only looked at the start of the string.
    if ('\n' in trimmed || '\r' in trimmed) return false
    return trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
}

/** [isHttpEntryUrl], plus the search pseudo-URLs a retried task may carry. */
fun isHttpOrSearchEntryUrl(url: String?): Boolean =
    isHttpEntryUrl(url) ||
        (url != null &&
            '\n' !in url.trim() &&
            '\r' !in url.trim() &&
            StreamClassifier.isSearchPseudoUrl(url))

fun matchUrlFromClipboard(string: String, isMatchingMultiLink: Boolean = false): String {
    findURLsFromString(string, !isMatchingMultiLink).joinToString(separator = "\n").run {
        if (isEmpty()) ToastUtil.makeToast(R.string.paste_fail_msg)
        else ToastUtil.makeToast(R.string.paste_msg)
        return this
    }
}

fun matchUrlFromSharedText(s: String): String {
    findURLsFromString(s, true).joinToString(separator = "\n").run {
        if (isEmpty()) ToastUtil.makeToast(R.string.share_fail_msg)
        //            else makeToast(R.string.share_success_msg)
        return this
    }
}

/** All URLs in the shared text, for SEND_MULTIPLE and multi-link shares. */
fun matchAllUrlsFromSharedText(s: String): String {
    findURLsFromString(s, false).joinToString(separator = "\n").run {
        if (isEmpty()) ToastUtil.makeToast(R.string.share_fail_msg)
        return this
    }
}

/**
 * Boundary-split a fused URL pair and drop schemeless debris. The URL regex
 * swallows a second scheme because ':' and '/' are legal URL characters
 * ("…jNQXAC9IVRwhttps://youtu.be/…"). A split only happens when the scheme
 * does not sit right after a query marker ('?', '=', '&'), where the scheme
 * is a parameter value ("?url=https://…") rather than a new link.
 */
fun splitFusedUrls(token: String): List<String> =
    listOf(0)
        .plus(embeddedSchemeIndices(token))
        .plus(token.length)
        .zipWithNext { a, b -> token.substring(a, b) }
        .map(::trimTrailingUrlTail)
        .filter { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }

private fun embeddedSchemeIndices(s: String): List<Int> =
    Regex("(?i)https?://")
        .findAll(s)
        .map { it.range.first }
        .filter { i -> i > 0 && s[i - 1] !in "?=&" }
        .toList()

/**
 * Drops sentence punctuation and closing parentheses that are not balanced
 * inside the URL, so `(https://en.wikipedia.org/wiki/Foo_(bar))` keeps the
 * wiki URL intact while `(see https://example.com/a)` loses the wrapper.
 */
private fun trimTrailingUrlTail(url: String): String {
    var end = url.length
    while (end > 0) {
        val last = url[end - 1]
        if (last in ".,;:!?") {
            end--
            continue
        }
        if (last == ')') {
            val prefix = url.substring(0, end)
            if (prefix.count { it == ')' } > prefix.count { it == '(' }) {
                end--
                continue
            }
        }
        break
    }
    return url.substring(0, end)
}

fun Number?.toBitrateText(): String {
    val br = this?.toFloat() ?: return ""
    return when {
        br <= 0f -> "" // i don't care
        br < 1024f -> "%.1f Kbps".format(br)

        else -> "%.2f Mbps".format(br / 1024f)
    }
}

fun getErrorReport(th: Throwable, url: String, message: String = ""): String =
    App.getVersionReport() + "\nURL: ${url}\n${message.ifBlank { th.message.orEmpty() }}"

@Deprecated(
    "Use findURLsFromString instead",
    ReplaceWith("findURLsFromString(s, !isMatchingMultiLink).joinToString(separator = \"\\n\")"),
)
fun matchUrlFromString(s: String, isMatchingMultiLink: Boolean = false): String =
    findURLsFromString(s, !isMatchingMultiLink).joinToString(separator = "\n")

fun findURLsFromString(input: String, firstMatchOnly: Boolean = false): List<String> {
    val result = mutableListOf<String>()
    val pattern = Pattern.compile(URL_REGEX_PATTERN)

    with(pattern.matcher(input)) {
        if (!firstMatchOnly) {
            while (find()) {
                result += splitFusedUrls(group())
            }
        } else {
            if (find()) result += splitFusedUrls(group()).take(1)
        }
    }
    return result
}

fun connectWithDelimiter(vararg strings: String?, delimiter: String): String =
    strings
        .toList()
        .filter { !it.isNullOrBlank() }
        .joinToString(separator = delimiter) { it.toString() }

fun connectWithBlank(s1: String, s2: String): String {
    val blank = if (s1.isEmpty() || s2.isEmpty()) "" else " "
    return s1 + blank + s2
}
