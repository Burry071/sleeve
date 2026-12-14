package com.sleeve.app.download.engine

import com.sleeve.app.util.isYouTubeUrl
import com.sleeve.app.util.youTubeIdFrom
import java.net.URI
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

/**
 * What the browser screen does when the WebView reports the page it shows,
 * from onPageStarted or doUpdateVisitedHistory. YouTube's mobile site and other
 * SPAs move between videos with history.pushState, which only reaches
 * doUpdateVisitedHistory, so both callbacks go through here.
 */
internal enum class BrowserPageChange {
    /** Same page as before (or a reload): keep the current offers. */
    SAME_PAGE,

    /** Another http(s) page: offers from the previous page are dropped. */
    NEW_PAGE,

    /** Not a browsable http(s) URL (about:blank teardown, blocked scheme): ignore. */
    IGNORED,
}

internal fun classifyBrowserPageChange(
    previousUrl: String,
    reportedUrl: String?,
): BrowserPageChange {
    if (!isAllowedBrowserNavigationUrl(reportedUrl, resolveDns = false)) return BrowserPageChange.IGNORED
    return if (isSameDocument(previousUrl, reportedUrl.orEmpty())) {
        BrowserPageChange.SAME_PAGE
    } else {
        BrowserPageChange.NEW_PAGE
    }
}

/**
 * Query params YouTube rewrites in place with replaceState. Only on YouTube:
 * elsewhere `t` or `si` can name the page itself (phpBB's viewtopic.php?t=).
 */
private val YOUTUBE_IN_PLACE_PARAMS = setOf("pp", "t", "feature", "si")

/**
 * Anchors and replaceState rewrites keep the same document. Two YouTube URLs
 * are the same page exactly when they name the same video.
 */
internal fun isSameDocument(a: String, b: String): Boolean {
    if (a == b) return true
    val idA = youTubeIdFrom(a)
    val idB = youTubeIdFrom(b)
    if (idA != null || idB != null) return idA == idB
    return documentKey(a) == documentKey(b)
}

private fun documentKey(url: String): String {
    val key = StreamCaptureRanker.normalizeUrlKey(url)
    val inPlace = if (isYouTubeUrl(url)) YOUTUBE_IN_PLACE_PARAMS else emptySet()
    val base = key.substringBefore('?')
    val query =
        key.substringAfter('?', "")
            .split('&')
            .filter { param ->
                val name = param.substringBefore('=').lowercase()
                name.isNotEmpty() && name !in inPlace && !name.startsWith("utm_")
            }
    return if (query.isEmpty()) base else base + "?" + query.joinToString("&")
}

/**
 * The "No downloadable video found yet" bar. A DRM request always shows it.
 * Otherwise only on a page that looks like one video: YouTube pages with a
 * video already get the chip, and its home, feeds and a site's front page
 * autoplay previews that are not what the user came for.
 */
internal fun shouldShowNoVideoHint(
    pageUrl: String,
    offerCount: Int,
    isLoading: Boolean,
    hasPlayer: Boolean,
    drmDetected: Boolean,
): Boolean {
    if (offerCount > 0 || isLoading) return false
    if (drmDetected) return true
    if (!hasPlayer || isYouTubeUrl(pageUrl)) return false
    val path = runCatching { URI(pageUrl.trim()).path }.getOrNull().orEmpty()
    return path.trim('/').isNotEmpty()
}

/**
 * Players often ask for protected media only to check support, so that counts
 * as DRM once playback started. A manifest that names a DRM key system counts
 * right away.
 */
internal fun pageDrmSignal(
    protectedMediaRequested: Boolean,
    playbackStarted: Boolean,
    buckets: RankedStreamBuckets,
): Boolean = (protectedMediaRequested && playbackStarted) || buckets.other.any { it.drm }

/**
 * Players often ask for DRM only to check support and then play a clear
 * stream. Once a real stream was found, the DRM note would be wrong.
 */
internal fun showsDrmNote(drmDetected: Boolean, buckets: RankedStreamBuckets): Boolean =
    drmDetected && buckets.primary.isEmpty()
