package com.sleeve.app.ui.page.browser

import android.content.Context
import android.os.SystemClock
import android.webkit.WebView
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sleeve.app.download.engine.BROWSER_PAGE_WATCH_JS
import com.sleeve.app.download.engine.BROWSER_PLAYER_PROBE_JS
import com.sleeve.app.download.engine.ManifestProbeBudget
import com.sleeve.app.download.engine.PageSignal
import com.sleeve.app.download.engine.StreamCapture
import com.sleeve.app.download.engine.StreamCaptureRanker
import com.sleeve.app.download.engine.applyManifestFacts
import com.sleeve.app.download.engine.capturesFromPlayerProbe
import com.sleeve.app.download.engine.manifestProbeCap
import com.sleeve.app.download.engine.needsManifestProbe
import com.sleeve.app.download.engine.probeFoundPlayer
import com.sleeve.app.download.engine.probeManifest
import com.sleeve.app.download.engine.resolvePageOffer
import com.sleeve.app.download.ramInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What the browser found on the current page and the probes that look for more. A new page
 * bumps [pageGeneration], and results for an older page are dropped.
 */
@Stable
internal class BrowserOfferState(
    private val scope: CoroutineScope,
    manifestProbeCap: Int,
    private val webViewRef: MutableState<WebView?>,
    private val currentPageUrlRef: AtomicReference<String>,
    private val webViewUaRef: AtomicReference<String>,
) {
    var capturedStreams by mutableStateOf<List<StreamCapture>>(emptyList())
    var pageTitle by mutableStateOf("")
    var previousPageTitle by mutableStateOf("")
    var pageHasPlayer by mutableStateOf(false)
    var drmDetected by mutableStateOf(false)
    var pagePlaybackStarted by mutableStateOf(false)
    val pageGeneration = AtomicLong(0L)
    // Per-request Authorization headers, in memory only; never logged or persisted.
    val capturedAuthHeaders = ConcurrentHashMap<String, Map<String, String>>()
    private val lastSignalProbeMs = AtomicLong(0L)
    private val manifestBudget = ManifestProbeBudget(manifestProbeCap)
    private val manifestProbeLock = Mutex()

    fun merge(found: List<StreamCapture>) {
        capturedStreams = found.fold(capturedStreams, ::mergeCapturedStream)
    }

    fun resolveOffer(url: String) {
        scope.resolvePageOffer(pageGeneration.get(), pageGeneration, url) { page ->
            capturedStreams = mergeCapturedStream(capturedStreams, page)
        }
    }

    fun beginPage(url: String) {
        capturedAuthHeaders.clear()
        capturedStreams = emptyList()
        previousPageTitle = pageTitle.ifBlank { previousPageTitle }
        pageTitle = ""
        pageHasPlayer = false
        drmDetected = false
        pagePlaybackStarted = false
        pageGeneration.incrementAndGet()
        resolveOffer(url)
    }

    // One capped read per manifest, one at a time, so the row shows the real
    // kind, the best height and DRM, and a master's variants fold into it.
    fun probeManifests(captures: List<StreamCapture>, gen: Long) {
        for (capture in captures) {
            if (!needsManifestProbe(capture)) continue
            val key = StreamCaptureRanker.normalizeUrlKey(capture.url)
            if (capturedStreams.any { key in it.variantKeys }) continue
            if (!manifestBudget.tryStart(gen, capture.url)) continue
            scope.launch {
                val facts =
                    manifestProbeLock.withLock {
                        if (pageGeneration.get() != gen) null
                        else withContext(Dispatchers.IO) { probeManifest(capture) }
                    } ?: return@launch
                if (pageGeneration.get() != gen) return@launch
                val current =
                    capturedStreams.firstOrNull { StreamCaptureRanker.normalizeUrlKey(it.url) == key }
                capturedStreams = putProbedStream(capturedStreams, applyManifestFacts(current ?: capture, facts))
            }
        }
    }

    // Embedded players are found by reading the DOM. onPageFinished runs this,
    // and so does a pushState navigation, which never reaches onPageFinished.
    fun schedulePlayerProbe(view: WebView) {
        val gen = pageGeneration.get()
        val probe =
            Runnable {
                if (webViewRef.value !== view || pageGeneration.get() != gen) {
                    return@Runnable
                }
                runCatching {
                    view.evaluateJavascript(BROWSER_PAGE_WATCH_JS, null)
                    view.evaluateJavascript(BROWSER_PLAYER_PROBE_JS) { payload ->
                        if (webViewRef.value !== view || pageGeneration.get() != gen) {
                            return@evaluateJavascript
                        }
                        val probePageUrl = currentPageUrlRef.get()
                        val probeUserAgent = webViewUaRef.get()
                        scope.launch {
                            val (found, hasPlayer) =
                                withContext(Dispatchers.IO) {
                                    capturesFromPlayerProbe(
                                        payload = payload,
                                        pageUrl = probePageUrl,
                                        userAgent = probeUserAgent,
                                    ) to probeFoundPlayer(payload)
                                }
                            if (webViewRef.value !== view || pageGeneration.get() != gen) {
                                return@launch
                            }
                            if (hasPlayer) pageHasPlayer = true
                            merge(found)
                            probeManifests(found, gen)
                        }
                    }
                }
            }
        view.post(probe)
        view.postDelayed(probe, PLAYER_PROBE_DELAY_MS)
    }

    // Play pressed or a player added after load: look again, at most every 2 s.
    fun onPageSignal(view: WebView, signal: PageSignal) {
        if (signal == PageSignal.PLAYBACK) pagePlaybackStarted = true
        val now = SystemClock.uptimeMillis()
        if (now - lastSignalProbeMs.get() < PAGE_SIGNAL_PROBE_GAP_MS) return
        lastSignalProbeMs.set(now)
        schedulePlayerProbe(view)
    }
}

private const val MAX_CAPTURED_STREAMS_PER_PAGE = 60
private const val PLAYER_PROBE_DELAY_MS = 1_600L
private const val PAGE_SIGNAL_PROBE_GAP_MS = 2_000L

internal fun manifestProbeCapFor(context: Context): Int {
    val ram = context.ramInfo() ?: return manifestProbeCap(0L, false)
    return manifestProbeCap(ram.totalBytes, ram.isLowRamDevice)
}

private fun putProbedStream(existing: List<StreamCapture>, probed: StreamCapture): List<StreamCapture> {
val key = StreamCaptureRanker.normalizeUrlKey(probed.url)
val index = existing.indexOfFirst { StreamCaptureRanker.normalizeUrlKey(it.url) == key }
return if (index >= 0) existing.toMutableList().apply { set(index, probed) } else mergeCapturedStream(existing, probed)
}

private fun mergeCapturedStream(
    existing: List<StreamCapture>,
    incoming: StreamCapture,
): List<StreamCapture> {
    val incomingKey = StreamCaptureRanker.normalizeUrlKey(incoming.url)
    val existingIndex =
        existing.indexOfFirst { StreamCaptureRanker.normalizeUrlKey(it.url) == incomingKey }
    if (existingIndex >= 0) {
        val current = existing[existingIndex]
        if (incoming.estimatedSizeBytes <= current.estimatedSizeBytes) return existing
        // Keep what the manifest probe learned about this URL.
        val updated =
            incoming.copy(
                drm = current.drm || incoming.drm,
                variantKeys = current.variantKeys + incoming.variantKeys,
            )
        return existing.toMutableList().apply { set(existingIndex, updated) }
    }
    val next =
        if (existing.size >= MAX_CAPTURED_STREAMS_PER_PAGE) {
            existing.drop(existing.size - MAX_CAPTURED_STREAMS_PER_PAGE + 1) + incoming
        } else {
            existing + incoming
        }
    return next
}
