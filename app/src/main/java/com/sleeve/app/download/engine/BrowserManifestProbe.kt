package com.sleeve.app.download.engine

import com.sleeve.app.download.isLowRamProfile
import java.net.URI

/** What one capped manifest read says about a captured stream. */
internal data class ManifestFacts(
    val kind: StreamMediaKind,
    val drm: Boolean = false,
    val variantKeys: Set<String> = emptySet(),
    val topHeight: Int = 0,
)

/** Enough for a master playlist or an MPD's header, never a whole media playlist. */
internal const val MAX_MANIFEST_PROBE_BYTES = 64 * 1024

private const val MAX_VARIANT_KEYS = 64

private val STREAM_INF_RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
private val HLS_URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")
private val DASH_HEIGHT_REGEX = Regex("""\sheight="(\d+)"""", RegexOption.IGNORE_CASE)

internal fun manifestProbeCap(totalRamBytes: Long, isLowRamDevice: Boolean): Int =
    if (isLowRamProfile(totalRamBytes, isLowRamDevice)) 3 else 6

/**
 * Probes per page load. Each URL counts once and a new page resets the count, so a busy player
 * cannot trigger unbounded fetches.
 */
internal class ManifestProbeBudget(private val maxFetches: Int) {
    private var generation = -1L
    private val started = HashSet<String>()

    @Synchronized
    fun tryStart(pageGeneration: Long, url: String): Boolean {
        if (pageGeneration != generation) {
            generation = pageGeneration
            started.clear()
        }
        if (started.size >= maxFetches) return false
        return started.add(StreamCaptureRanker.normalizeUrlKey(url))
    }
}

internal fun manifestFactsFrom(classification: StreamClassification): ManifestFacts? {
    val text = classification.manifestText
    return when (classification.kind) {
        StreamKind.HLS_MANIFEST -> hlsFacts(text, classification.finalUrl)
        StreamKind.DASH_MANIFEST -> ManifestFacts(StreamMediaKind.DASH, topHeight = dashTopHeight(text))
        StreamKind.DRM_PROTECTED ->
            ManifestFacts(
                kind = if (text.startsWith("#EXTM3U")) StreamMediaKind.HLS else StreamMediaKind.DASH,
                drm = true,
            )
        else -> null
    }
}

private fun hlsFacts(text: String, baseUrl: String): ManifestFacts {
    val keys = LinkedHashSet<String>()
    var topHeight = 0
    var expectVariantUri = false
    for (raw in text.lineSequence()) {
        if (keys.size >= MAX_VARIANT_KEYS) break
        val line = raw.trim()
        when {
            line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) -> {
                STREAM_INF_RESOLUTION_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let {
                    topHeight = maxOf(topHeight, it)
                }
                expectVariantUri = true
            }
            line.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                line.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) ->
                HLS_URI_ATTR_REGEX.find(line)?.groupValues?.get(1)?.let { resolveKey(baseUrl, it) }?.let(keys::add)
            line.isEmpty() || line.startsWith("#") -> Unit
            expectVariantUri -> {
                resolveKey(baseUrl, line)?.let(keys::add)
                expectVariantUri = false
            }
        }
    }
    return ManifestFacts(StreamMediaKind.HLS, variantKeys = keys, topHeight = topHeight)
}

private fun dashTopHeight(text: String): Int =
    DASH_HEIGHT_REGEX.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0

private fun resolveKey(baseUrl: String, ref: String): String? =
    runCatching { URI(baseUrl).resolve(ref.trim()).toString() }
        .getOrNull()
        ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        ?.let(StreamCaptureRanker::normalizeUrlKey)

/** The capture as the manifest describes it: real kind, best height, DRM flag, variants. */
internal fun applyManifestFacts(capture: StreamCapture, facts: ManifestFacts): StreamCapture {
    val heightLabel =
        when {
            facts.topHeight >= 2160 -> "4K"
            facts.topHeight > 0 -> "${facts.topHeight}p"
            else -> null
        }
    val label =
        heightLabel
            ?: capture.label.ifBlank { if (facts.kind == StreamMediaKind.HLS) "HLS" else "DASH" }
    return capture.copy(
        mediaKind = facts.kind,
        drm = capture.drm || facts.drm,
        variantKeys = capture.variantKeys + facts.variantKeys,
        label = label,
    )
}

/**
 * One capped read of a captured manifest, with the User-Agent the page used
 * and, only when the WebView request itself carried one, a Referer cut down
 * by [refererForRequest]. The page-address fallback in [StreamCapture.referer]
 * never goes out on this automatic fetch. Session headers never go out. The
 * pinned client checks every redirect hop against private and metadata
 * addresses and drops the Referer on a cross-origin hop.
 */
internal fun probeManifest(
    capture: StreamCapture,
    classify: (String, Map<String, String>) -> StreamClassification = { url, headers ->
        StreamClassifier.classify(url, requestHeaders = headers, maxBodyBytes = MAX_MANIFEST_PROBE_BYTES)
    },
): ManifestFacts? {
    if (!isSafeRemoteUrl(capture.url)) return null
    val headers = buildMap {
        if (capture.refererFromWebView) {
            refererForRequest(capture.referer, capture.url)?.let { put("Referer", it) }
        }
        if (capture.userAgent.isNotBlank()) put("User-Agent", capture.userAgent)
    }
    return runCatching { manifestFactsFrom(classify(capture.url, headers)) }.getOrNull()
}

/** HLS, DASH, and URLs of unknown kind: each gets one manifest probe. */
internal fun needsManifestProbe(capture: StreamCapture): Boolean =
    capture.mediaKind == StreamMediaKind.HLS ||
        capture.mediaKind == StreamMediaKind.DASH ||
        capture.mediaKind == StreamMediaKind.OTHER
