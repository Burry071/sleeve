package com.sleeve.app.download.engine

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Everything the in-app browser can offer for one request URL: the page
 * itself when yt-dlp supports it, a direct media file, and media or page
 * URLs nested in the query (iframe players). Each candidate still has to
 * pass [isSafeRemoteUrl].
 */
internal fun capturesForBrowserRequest(
    url: String,
    requestHeaders: Map<String, String> = emptyMap(),
    responseContentType: String? = null,
    pageUrl: String = "",
    userAgent: String = "",
    detectedAtMs: Long = System.currentTimeMillis(),
): List<StreamCapture> {
    val found = LinkedHashMap<String, StreamCapture>()
    fun add(capture: StreamCapture?) {
        if (capture == null) return
        val key = StreamCaptureRanker.normalizeUrlKey(capture.url)
        if (!found.containsKey(key)) found[key] = capture
    }
    add(
        extractorPageCapture(
            url = url,
            pageUrl = pageUrl,
            userAgent = userAgent,
            detectedAtMs = detectedAtMs,
        ),
    )
    add(
        StreamCaptureRanker.classifyInterceptedStream(
            url = url,
            requestHeaders = requestHeaders,
            responseContentType = responseContentType,
            pageUrl = pageUrl,
            userAgent = userAgent,
            detectedAtMs = detectedAtMs,
        ),
    )
    val referer = pageUrl.ifBlank { url }
    for (nested in StreamCaptureRanker.nestedMediaUrls(url)) {
        add(
            extractorPageCapture(
                url = nested,
                pageUrl = referer,
                userAgent = userAgent,
                detectedAtMs = detectedAtMs,
            ),
        )
        add(
            StreamCaptureRanker.classifyInterceptedStream(
                url = nested,
                pageUrl = referer,
                userAgent = userAgent,
                detectedAtMs = detectedAtMs,
            ),
        )
    }
    return found.values.toList()
}

/**
 * Runs the DNS-resolving page-offer check for the in-app browser on [Dispatchers.IO]
 * and applies the result on the caller's dispatcher, unless [pageGeneration] moved
 * on (the user opened another page) while DNS was running.
 *
 * The browser screen calls this from the UI thread, where a DNS lookup throws
 * NetworkOnMainThreadException and would hide the "Download this page" chip.
 */
internal fun CoroutineScope.resolvePageOffer(
    generation: Long,
    pageGeneration: AtomicLong,
    url: String,
    apply: (StreamCapture) -> Unit,
): Job =
    launch {
        val page = withContext(Dispatchers.IO) { extractorPageCapture(url) } ?: return@launch
        if (!isCurrentBrowserPage(generation, pageGeneration.get())) return@launch
        apply(page)
    }

/** True when a background browser result started in [started] still belongs to the page on screen. */
internal fun isCurrentBrowserPage(started: Long, current: Long): Boolean = started == current
