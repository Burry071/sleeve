package com.sleeve.app.ui.page.browser

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.sleeve.app.R
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.engine.BROWSER_PAGE_WATCH_JS
import com.sleeve.app.download.engine.BROWSER_PLAYER_PROBE_JS
import com.sleeve.app.download.engine.BrowserPageChange
import com.sleeve.app.download.engine.ManifestProbeBudget
import com.sleeve.app.download.engine.PageSignal
import com.sleeve.app.download.engine.SniffAdBlocker
import com.sleeve.app.download.engine.StreamCapture
import com.sleeve.app.download.engine.StreamCaptureRanker
import com.sleeve.app.download.engine.StreamMediaKind
import com.sleeve.app.download.engine.applyManifestFacts
import com.sleeve.app.download.engine.capturesForBrowserRequest
import com.sleeve.app.download.engine.capturesFromPlayerProbe
import com.sleeve.app.download.engine.classifyBrowserPageChange
import com.sleeve.app.download.engine.enqueueCapturedStream
import com.sleeve.app.download.engine.formatBrowserDisplayHost
import com.sleeve.app.download.engine.freshPageTitle
import com.sleeve.app.download.engine.isAllowedBrowserNavigationUrl
import com.sleeve.app.download.engine.isAllowedBrowserSubresourceUrl
import com.sleeve.app.download.engine.manifestProbeCap
import com.sleeve.app.download.engine.needsManifestProbe
import com.sleeve.app.download.engine.normalizeUserAddressInput
import com.sleeve.app.download.engine.pageDrmSignal
import com.sleeve.app.download.engine.pageSignalOf
import com.sleeve.app.download.engine.probeFoundPlayer
import com.sleeve.app.download.engine.probeManifest
import com.sleeve.app.download.engine.resolvePageOffer
import com.sleeve.app.download.engine.shouldShowNoVideoHint
import com.sleeve.app.ui.common.HapticFeedback.slightHapticFeedback
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private const val MAX_CAPTURED_STREAMS_PER_PAGE = 60
private const val MAX_AUTH_HEADER_ENTRIES = 64

/**
 * Only collapse the editable URL field back to the compact domain host after
 * the field actually gained focus and later blurred (never on initial Inactive
 * attachment before FocusRequester.requestFocus runs).
 */
internal fun shouldCollapseUrlBarOnBlur(
    isFocused: Boolean,
    hadFocus: Boolean,
    currentPageUrl: String,
): Boolean = !isFocused && hadFocus && currentPageUrl.isNotBlank()

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SniffBrowserPage(
    onNavigateBack: () -> Unit,
    initialUrl: String = "",
    downloader: DownloaderV2 = koinInject(),
) {
    val context = LocalContext.current
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val reducedMotion = rememberBrowserReducedMotion()

    val initialTarget =
        remember(initialUrl) {
            initialUrl.takeIf { it.isNotBlank() }?.let { normalizeUserAddressInput(it) }
        }

    var addressText by rememberSaveable { mutableStateOf(initialTarget ?: initialUrl) }
    var currentPageUrl by rememberSaveable { mutableStateOf(initialTarget.orEmpty()) }
    var urlFieldFocused by remember { mutableStateOf(false) }
    val urlFocusRequester = remember { FocusRequester() }
    val currentPageUrlRef = remember {
        AtomicReference(currentPageUrl.ifBlank { initialTarget.orEmpty() })
    }
    val pageGeneration = remember { AtomicLong(0L) }

    var adBlockEnabled by rememberSaveable { mutableStateOf(true) }
    val adBlockEnabledRef = remember { AtomicBoolean(true) }
    SideEffect { adBlockEnabledRef.set(adBlockEnabled) }

    var canGoBack by remember { mutableStateOf(false) }
    var loadingProgress by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }
    var capturedStreams by remember { mutableStateOf<List<StreamCapture>>(emptyList()) }
    var showStreamSheet by remember { mutableStateOf(false) }
    var pageTitle by remember { mutableStateOf("") }
    var previousPageTitle by remember { mutableStateOf("") }
    var pageHasPlayer by remember { mutableStateOf(false) }
    var drmDetected by remember { mutableStateOf(false) }
    var pagePlaybackStarted by remember { mutableStateOf(false) }
    val lastSignalProbeMs = remember { AtomicLong(0L) }
    val manifestBudget =
        remember { ManifestProbeBudget(manifestProbeCapFor(context)) }
    val manifestProbeLock = remember { Mutex() }

    val webViewRef = remember { mutableStateOf<WebView?>(null) }
    val webViewUaRef = remember { AtomicReference("") }
    // Ephemeral in-memory storage for per-request Authorization headers only; never logged or persisted.
    val capturedAuthHeaders = remember { ConcurrentHashMap<String, Map<String, String>>() }

    val rankedBuckets =
        remember(capturedStreams, pageTitle) {
            val ranked = StreamCaptureRanker.rankAndPartition(capturedStreams)
            if (pageTitle.isBlank()) ranked
            else ranked.copy(primary = ranked.primary.map { it.copy(pageTitle = pageTitle) })
        }
    val pageDrm = pageDrmSignal(drmDetected, pagePlaybackStarted, rankedBuckets)
    val offerCount =
        rankedBuckets.primary.size + rankedBuckets.embedded.size + rankedBuckets.other.size
    val pageDownloadOnly =
        offerCount == 1 && rankedBuckets.primary.singleOrNull()?.mediaKind == StreamMediaKind.PAGE
    val displayHost = remember(currentPageUrl) { formatBrowserDisplayHost(currentPageUrl) }
    var previousStreamCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(offerCount, reducedMotion) {
        if (!reducedMotion && previousStreamCount == 0 && offerCount >= 1) {
            view.slightHapticFeedback()
        }
        previousStreamCount = offerCount
    }

    LaunchedEffect(urlFieldFocused) {
        if (urlFieldFocused) {
            runCatching { urlFocusRequester.requestFocus() }
        }
    }

    fun resolveOffer(url: String) {
        scope.resolvePageOffer(pageGeneration.get(), pageGeneration, url) { page ->
            capturedStreams = mergeCapturedStream(capturedStreams, page)
        }
    }

    fun showPageUrl(url: String) {
        currentPageUrlRef.set(url)
        currentPageUrl = url
        // Never replace what the user is typing.
        if (!urlFieldFocused) addressText = url
    }

    fun beginPage(url: String) {
        showPageUrl(url)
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

    // Shared by onPageStarted and doUpdateVisitedHistory. YouTube mobile moves
    // between videos with history.pushState, which only the second one sees.
    // A normal load reports the same URL to both, so only the first one counts.
    fun onBrowserPageUrl(reportedUrl: String?, isReload: Boolean = false): BrowserPageChange {
        val change = classifyBrowserPageChange(currentPageUrlRef.get(), reportedUrl)
        val url = reportedUrl.orEmpty()
        when (change) {
            BrowserPageChange.IGNORED -> Unit
            BrowserPageChange.NEW_PAGE -> beginPage(url)
            BrowserPageChange.SAME_PAGE -> {
                // An anchor or a replaceState rewrite: keep everything found so far.
                if (url != currentPageUrlRef.get()) showPageUrl(url)
                val hasPageOffer =
                    capturedStreams.any { it.mediaKind == StreamMediaKind.PAGE && !it.embedded }
                if (isReload && !hasPageOffer) resolveOffer(url)
            }
        }
        return change
    }

    fun navigateToAddress(raw: String) {
        val target = normalizeUserAddressInput(raw)
        if (target == null) {
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(
                    message = context.getString(R.string.browser_blocked_scheme),
                    duration = SnackbarDuration.Short,
                )
            }
            return
        }
        focusManager.clearFocus()
        urlFieldFocused = false
        keyboardController?.hide()
        beginPage(target)
        webViewRef.value?.loadUrl(target)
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
                            var next = capturedStreams
                            for (capture in found) {
                                next = mergeCapturedStream(next, capture)
                            }
                            capturedStreams = next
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

    BackHandler(enabled = canGoBack) { webViewRef.value?.goBack() }

    DisposableEffect(Unit) {
        onDispose {
            pageGeneration.incrementAndGet()
            capturedAuthHeaders.clear()
            val wv = webViewRef.value
            webViewRef.value = null
            if (wv != null) {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.removeAllViews()
                wv.destroy()
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(modifier = Modifier.fillMaxWidth().statusBarsPadding()) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.close),
                            )
                        }

                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.weight(1f).height(40.dp),
                        ) {
                            Box(
                                modifier =
                                    Modifier.fillMaxSize()
                                        .clickable(
                                            enabled = !urlFieldFocused && displayHost.isNotBlank()
                                        ) {
                                            urlFieldFocused = true
                                        }
                                        .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (!urlFieldFocused && displayHost.isNotBlank()) {
                                    Text(
                                        text = displayHost,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                } else {
                                    var textFieldHadFocus by remember { mutableStateOf(false) }
                                    BasicTextField(
                                        value = addressText,
                                        onValueChange = { addressText = it },
                                        singleLine = true,
                                        textStyle =
                                            MaterialTheme.typography.bodyMedium.copy(
                                                color = MaterialTheme.colorScheme.onSurface
                                            ),
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        keyboardOptions =
                                            KeyboardOptions(
                                                keyboardType = KeyboardType.Uri,
                                                imeAction = ImeAction.Go,
                                            ),
                                        keyboardActions =
                                            KeyboardActions(
                                                onGo = { navigateToAddress(addressText) }
                                            ),
                                        modifier =
                                            Modifier.fillMaxWidth()
                                                .focusRequester(urlFocusRequester)
                                                .onFocusChanged { focusState ->
                                                    if (focusState.isFocused) {
                                                        textFieldHadFocus = true
                                                    } else if (
                                                        shouldCollapseUrlBarOnBlur(
                                                            isFocused = focusState.isFocused,
                                                            hadFocus = textFieldHadFocus,
                                                            currentPageUrl = currentPageUrl,
                                                        )
                                                    ) {
                                                        urlFieldFocused = false
                                                        addressText = currentPageUrl
                                                    }
                                                },
                                        decorationBox = { innerTextField ->
                                            if (addressText.isEmpty()) {
                                                Text(
                                                    text =
                                                        stringResource(
                                                            R.string.browser_url_placeholder
                                                        ),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color =
                                                        MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            innerTextField()
                                        },
                                    )
                                }
                            }
                        }

                        IconButton(
                            onClick = { webViewRef.value?.goBack() },
                            enabled = canGoBack,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.browser_back),
                            )
                        }

                        IconButton(
                            onClick = {
                                val wv = webViewRef.value
                                if (isLoading) {
                                    wv?.stopLoading()
                                    isLoading = false
                                } else if (currentPageUrl.isNotBlank()) {
                                    wv?.reload()
                                }
                            }
                        ) {
                            Icon(
                                imageVector =
                                    if (isLoading) Icons.Rounded.Close else Icons.Rounded.Refresh,
                                contentDescription =
                                    stringResource(
                                        if (isLoading) R.string.browser_stop
                                        else R.string.browser_refresh
                                    ),
                            )
                        }

                        IconButton(
                            onClick = {
                                view.slightHapticFeedback()
                                adBlockEnabled = !adBlockEnabled
                            }
                        ) {
                            Icon(
                                imageVector =
                                    if (adBlockEnabled) Icons.Rounded.Shield
                                    else Icons.Outlined.Shield,
                                contentDescription =
                                    stringResource(
                                        if (adBlockEnabled) R.string.browser_adblock_on
                                        else R.string.browser_adblock_off
                                    ),
                                tint =
                                    if (adBlockEnabled) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (isLoading && loadingProgress in 1..99) {
                        LinearProgressIndicator(
                            progress = { loadingProgress / 100f },
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams =
                            ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            allowFileAccess = false
                            allowContentAccess = false
                            @Suppress("DEPRECATION")
                            allowFileAccessFromFileURLs = false
                            @Suppress("DEPRECATION")
                            allowUniversalAccessFromFileURLs = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            javaScriptCanOpenWindowsAutomatically = false
                            setSupportMultipleWindows(false)
                            mediaPlaybackRequiresUserGesture = true
                        }
                        webViewUaRef.set(settings.userAgentString.orEmpty())

                        webViewClient =
                            object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): Boolean {
                                    val target = request?.url?.toString()
                                    return !isAllowedBrowserNavigationUrl(target)
                                }

                                override fun onPageStarted(
                                    view: WebView?,
                                    url: String?,
                                    favicon: Bitmap?,
                                ) {
                                    if (webViewRef.value !== view) return
                                    isLoading = true
                                    canGoBack = view?.canGoBack() == true
                                    onBrowserPageUrl(url)
                                }

                                override fun doUpdateVisitedHistory(
                                    view: WebView?,
                                    url: String?,
                                    isReload: Boolean,
                                ) {
                                    if (webViewRef.value !== view || view == null) return
                                    canGoBack = view.canGoBack()
                                    val change = onBrowserPageUrl(url, isReload)
                                    if (change == BrowserPageChange.NEW_PAGE) {
                                        schedulePlayerProbe(view)
                                    }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (webViewRef.value !== view || view == null) return
                                    isLoading = false
                                    canGoBack = view.canGoBack()
                                    if (!isAllowedBrowserNavigationUrl(url)) return
                                    schedulePlayerProbe(view)
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val reqUrl = request?.url?.toString() ?: return null
                                    if (!isAllowedBrowserSubresourceUrl(reqUrl)) {
                                        return WebResourceResponse(
                                            "text/plain",
                                            "utf-8",
                                            403,
                                            "Forbidden",
                                            emptyMap(),
                                            ByteArrayInputStream(ByteArray(0)),
                                        )
                                    }
                                    if (
                                        adBlockEnabledRef.get() &&
                                            SniffAdBlocker.isBlockedAdOrTrackerUrl(reqUrl)
                                    ) {
                                        return WebResourceResponse(
                                            "text/plain",
                                            "utf-8",
                                            ByteArrayInputStream(ByteArray(0)),
                                        )
                                    }
                                    val gen = pageGeneration.get()
                                    val reqHeaders = request.requestHeaders ?: emptyMap()
                                    val pageUrl = currentPageUrlRef.get()
                                    val captures =
                                        capturesForBrowserRequest(
                                            url = reqUrl,
                                            requestHeaders = reqHeaders,
                                            pageUrl = pageUrl,
                                            userAgent = webViewUaRef.get(),
                                        )
                                    // Listed only once the probe confirms it is a manifest.
                                    val candidate =
                                        if (captures.isEmpty() && !request.isForMainFrame) {
                                            StreamCaptureRanker.manifestCandidate(
                                                url = reqUrl,
                                                requestHeaders = reqHeaders,
                                                pageUrl = pageUrl,
                                                userAgent = webViewUaRef.get(),
                                            )
                                        } else {
                                            null
                                        }
                                    val found = captures + listOfNotNull(candidate)
                                    if (found.isNotEmpty() && pageGeneration.get() == gen) {
                                        val authHeaders = extractAuthHeaders(reqHeaders)
                                        if (authHeaders.isNotEmpty()) {
                                            for (capture in found) {
                                                if (capture.mediaKind == StreamMediaKind.PAGE) {
                                                    continue
                                                }
                                                val authKey =
                                                    StreamCaptureRanker.normalizeUrlKey(capture.url)
                                                if (
                                                    capturedAuthHeaders.size >=
                                                        MAX_AUTH_HEADER_ENTRIES &&
                                                        !capturedAuthHeaders.containsKey(authKey)
                                                ) {
                                                    capturedAuthHeaders.keys.firstOrNull()?.let {
                                                        capturedAuthHeaders.remove(it)
                                                    }
                                                }
                                                capturedAuthHeaders[authKey] = authHeaders
                                            }
                                        }
                                        view?.post {
                                            if (
                                                webViewRef.value !== view ||
                                                    pageGeneration.get() != gen
                                            ) {
                                                return@post
                                            }
                                            var next = capturedStreams
                                            for (capture in captures) {
                                                next = mergeCapturedStream(next, capture)
                                            }
                                            capturedStreams = next
                                            probeManifests(found, gen)
                                        }
                                    }
                                    return null
                                }
                            }

                        webChromeClient =
                            object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    if (webViewRef.value !== view) return
                                    loadingProgress = newProgress.coerceIn(0, 100)
                                    canGoBack = view?.canGoBack() == true
                                }

                                override fun onReceivedTitle(view: WebView?, title: String?) {
                                    if (webViewRef.value !== view || view == null) return
                                    pageSignalOf(title)?.let { signal ->
                                        onPageSignal(view, signal)
                                        return
                                    }
                                    pageTitle =
                                        freshPageTitle(title, currentPageUrlRef.get(), previousPageTitle)
                                }

                                // Nothing is ever granted: no camera, mic, location or
                                // protected media. A protected media request means the
                                // player wants DRM, which Sleeve can't download.
                                override fun onPermissionRequest(request: PermissionRequest?) {
                                    if (request == null) return
                                    if (
                                        PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID in
                                            request.resources.orEmpty()
                                    ) {
                                        drmDetected = true
                                    }
                                    request.deny()
                                }
                            }

                        webViewRef.value = this
                        val resumeTarget = currentPageUrl.ifBlank { initialTarget.orEmpty() }
                        if (isAllowedBrowserNavigationUrl(resumeTarget)) {
                            beginPage(resumeTarget)
                            loadUrl(resumeTarget)
                        }
                    }
                },
            )

            if (currentPageUrl.isBlank()) {
                BrowserEmptyOverlay(
                    adBlockEnabled = adBlockEnabled,
                    onToggleAdBlock = {
                        view.slightHapticFeedback()
                        adBlockEnabled = !adBlockEnabled
                    },
                )
            }

            AnimatedVisibility(
                visible = offerCount >= 1,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp),
                enter =
                    if (reducedMotion) {
                        fadeIn()
                    } else {
                        slideInVertically(
                            initialOffsetY = { it },
                            animationSpec =
                                spring(
                                    dampingRatio = Spring.DampingRatioLowBouncy,
                                    stiffness = Spring.StiffnessMediumLow,
                                ),
                        ) + fadeIn()
                    },
                exit =
                    if (reducedMotion) {
                        fadeOut()
                    } else {
                        slideOutVertically(targetOffsetY = { it }) + fadeOut()
                    },
            ) {
                Surface(
                    onClick = {
                        if (!reducedMotion) view.slightHapticFeedback()
                        showStreamSheet = true
                    },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shadowElevation = 6.dp,
                    tonalElevation = 4.dp,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text =
                                if (pageDownloadOnly) {
                                    stringResource(R.string.browser_download_this_page)
                                } else if (offerCount == 1) {
                                    stringResource(R.string.browser_streams_found_one)
                                } else {
                                    stringResource(R.string.browser_streams_found_many, offerCount)
                                },
                            style =
                                MaterialTheme.typography.labelLarge.copy(
                                    fontWeight = FontWeight.SemiBold
                                ),
                        )
                    }
                }
            }

            // Says why there is no download button on a page that has a player.
            AnimatedVisibility(
                visible =
                    shouldShowNoVideoHint(
                        pageUrl = currentPageUrl,
                        offerCount = offerCount,
                        isLoading = isLoading,
                        hasPlayer = pageHasPlayer,
                        drmDetected = pageDrm,
                    ),
                modifier =
                    Modifier.align(Alignment.BottomCenter)
                        .padding(start = 24.dp, end = 24.dp, bottom = 20.dp),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    shadowElevation = 2.dp,
                ) {
                    Text(
                        text =
                            stringResource(
                                if (pageDrm) R.string.card_error_drm_unsupported
                                else R.string.browser_no_video_yet
                            ),
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }

    if (showStreamSheet) {
        SniffStreamSheet(
            buckets = rankedBuckets,
            drmDetected = pageDrm,
            onGrabStream = { capture ->
                view.slightHapticFeedback()
                showStreamSheet = false
                scope.launch {
                    // CookieManager wants the UI thread, and this check is text-only.
                    val sessionHeaders = buildMap {
                        if (isAllowedBrowserNavigationUrl(capture.url)) {
                            runCatching { CookieManager.getInstance().getCookie(capture.url) }
                                .getOrNull()
                                ?.takeIf { it.isNotBlank() }
                                ?.let { put("Cookie", it) }
                            capturedAuthHeaders[StreamCaptureRanker.normalizeUrlKey(capture.url)]?.let {
                                putAll(it)
                            }
                        }
                    }
                    // Finish the enqueue even if the browser closes meanwhile.
                    val task =
                        withContext(NonCancellable + Dispatchers.IO) {
                            enqueueCapturedStream(
                                downloader = downloader,
                                capture = capture,
                                sessionHeaders = sessionHeaders,
                            )
                        }
                    snackbarHostState.currentSnackbarData?.dismiss()
                    if (task != null) {
                        val result =
                            snackbarHostState.showSnackbar(
                                message = context.getString(R.string.browser_added_to_downloads),
                                actionLabel = context.getString(R.string.browser_view_downloads),
                                duration = SnackbarDuration.Short,
                            )
                        if (result == SnackbarResult.ActionPerformed) {
                            onNavigateBack()
                        }
                    } else {
                        snackbarHostState.showSnackbar(
                            message = context.getString(R.string.browser_stream_blocked),
                            duration = SnackbarDuration.Short,
                        )
                    }
                }
            },
            onDismissRequest = { showStreamSheet = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BrowserEmptyOverlay(
    adBlockEnabled: Boolean,
    onToggleAdBlock: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxSize(),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(64.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.Language,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.browser_empty_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )

                Text(
                    text = stringResource(R.string.browser_empty_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )

                FlowRow(
                    horizontalArrangement =
                        Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Surface(
                        onClick = onToggleAdBlock,
                        shape = CircleShape,
                        color =
                            if (adBlockEnabled) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector =
                                    if (adBlockEnabled) Icons.Rounded.Shield
                                    else Icons.Outlined.Shield,
                                contentDescription = null,
                                tint =
                                    if (adBlockEnabled)
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text =
                                    stringResource(
                                        if (adBlockEnabled) R.string.browser_adblock_on
                                        else R.string.browser_adblock_off
                                    ),
                                style = MaterialTheme.typography.labelMedium,
                                color =
                                    if (adBlockEnabled)
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = stringResource(R.string.browser_non_drm_note),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}

private const val PLAYER_PROBE_DELAY_MS = 1_600L
private const val PAGE_SIGNAL_PROBE_GAP_MS = 2_000L

private fun manifestProbeCapFor(context: Context): Int {
    val am =
        context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return manifestProbeCap(0L, false)
    val memInfo = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    return manifestProbeCap(memInfo.totalMem, am.isLowRamDevice)
}

private fun putProbedStream(existing: List<StreamCapture>, probed: StreamCapture): List<StreamCapture> {
    val key = StreamCaptureRanker.normalizeUrlKey(probed.url)
    val index = existing.indexOfFirst { StreamCaptureRanker.normalizeUrlKey(it.url) == key }
    return if (index >= 0) existing.toMutableList().apply { set(index, probed) } else mergeCapturedStream(existing, probed)
}

private fun extractAuthHeaders(requestHeaders: Map<String, String>?): Map<String, String> {
    if (requestHeaders.isNullOrEmpty()) return emptyMap()
    val result = LinkedHashMap<String, String>(2)
    for ((key, value) in requestHeaders) {
        if (value.isBlank()) continue
        if (
            key.equals("Authorization", ignoreCase = true) ||
                key.equals("Proxy-Authorization", ignoreCase = true)
        ) {
            result[key] = value
        }
    }
    return result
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

@Composable
private fun rememberBrowserReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        val scale =
            runCatching {
                    Settings.Global.getFloat(
                        context.contentResolver,
                        Settings.Global.ANIMATOR_DURATION_SCALE,
                        1f,
                    )
                }
                .getOrDefault(1f)
        val lowRam =
            runCatching {
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    am?.isLowRamDevice == true
                }
                .getOrDefault(false)
        scale <= 0f || lowRam
    }
}
