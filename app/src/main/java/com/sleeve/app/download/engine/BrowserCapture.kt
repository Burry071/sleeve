package com.sleeve.app.download.engine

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
