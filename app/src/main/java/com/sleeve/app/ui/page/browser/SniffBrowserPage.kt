package com.sleeve.app.ui.page.browser

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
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
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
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
import com.sleeve.app.download.engine.AdBlockSites
import com.sleeve.app.download.engine.AdFilterLists
import com.sleeve.app.download.engine.BrowserPageChange
import com.sleeve.app.download.engine.SniffAdBlocker
import com.sleeve.app.download.engine.StreamCaptureRanker
import com.sleeve.app.download.engine.StreamMediaKind
import com.sleeve.app.download.engine.capturesForBrowserRequest
import com.sleeve.app.download.engine.classifyBrowserPageChange
import com.sleeve.app.download.engine.enqueueCapturedStream
import com.sleeve.app.download.engine.opensConfigureSheet
import com.sleeve.app.download.engine.formatBrowserDisplayHost
import com.sleeve.app.download.engine.freshPageTitle
import com.sleeve.app.download.engine.hostOf
import com.sleeve.app.download.engine.isAllowedBrowserNavigationUrl
import com.sleeve.app.download.engine.isAllowedBrowserSubresourceUrl
import com.sleeve.app.download.engine.normalizeUserAddressInput
import com.sleeve.app.download.engine.pageDrmSignal
import com.sleeve.app.download.engine.pageSignalOf
import com.sleeve.app.download.engine.shouldShowNoVideoHint
import com.sleeve.app.ui.common.HapticFeedback.slightHapticFeedback
import com.sleeve.app.ui.component.EmptyState
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject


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
    onConfigureDownload: (String) -> Unit,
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
            initialUrl.takeIf { it.isNotBlank() }?.let { normalizeUserAddressInput(it, resolveDns = false) }
        }

    var addressText by rememberSaveable { mutableStateOf(initialTarget ?: initialUrl) }
    var currentPageUrl by rememberSaveable { mutableStateOf(initialTarget.orEmpty()) }
    var urlFieldFocused by remember { mutableStateOf(false) }
    val urlFocusRequester = remember { FocusRequester() }
    val currentPageUrlRef = remember {
        AtomicReference(currentPageUrl.ifBlank { initialTarget.orEmpty() })
    }

    var adBlockEnabled by rememberSaveable { mutableStateOf(true) }
    val adBlockEnabledRef = remember { AtomicBoolean(true) }
    SideEffect { adBlockEnabledRef.set(adBlockEnabled) }
    // Requests blocked on the current page. WebView threads count into the atomic; the badge
    // reads it a few times a second on the main thread.
    val blockedCounter = remember { AtomicInteger(0) }
    var blockedCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(blockedCounter) {
        while (true) {
            blockedCount = blockedCounter.get()
            delay(250)
        }
    }
    // Set by a tapped navigation and kept through its redirects until the page finishes.
    val userNavigation = remember { AtomicBoolean(false) }
    fun toggleAdBlock() {
        adBlockEnabled = !adBlockEnabled
        AdBlockSites.setOff(browserHostOf(currentPageUrlRef.get()), off = !adBlockEnabled)
    }

    var canGoBack by remember { mutableStateOf(false) }
    var loadingProgress by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }
    var showStreamSheet by remember { mutableStateOf(false) }

    val webViewRef = remember { mutableStateOf<WebView?>(null) }
    val webViewUaRef = remember { AtomicReference("") }
    val offers = remember {
        BrowserOfferState(scope, manifestProbeCapFor(context), webViewRef, currentPageUrlRef, webViewUaRef)
    }

    val rankedBuckets =
        remember(offers.capturedStreams, offers.pageTitle) {
            val ranked = StreamCaptureRanker.rankAndPartition(offers.capturedStreams)
            if (offers.pageTitle.isBlank()) ranked
            else ranked.copy(primary = ranked.primary.map { it.copy(pageTitle = offers.pageTitle) })
        }
    val pageDrm = pageDrmSignal(offers.drmDetected, offers.pagePlaybackStarted, rankedBuckets)
    val offerCount = rankedBuckets.offerCount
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

    fun showPageUrl(url: String) {
        val host = browserHostOf(url)
        if (host != browserHostOf(currentPageUrlRef.get())) {
            blockedCounter.set(0)
            blockedCount = 0
            adBlockEnabled = !AdBlockSites.isOff(host)
        }
        currentPageUrlRef.set(url)
        currentPageUrl = url
        // Never replace what the user is typing.
        if (!urlFieldFocused) addressText = url
    }

    fun beginPage(url: String) {
        showPageUrl(url)
        offers.beginPage(url)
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
                    offers.capturedStreams.any { it.mediaKind == StreamMediaKind.PAGE && !it.embedded }
                if (isReload && !hasPageOffer) offers.resolveOffer(url)
            }
        }
        return change
    }

    val navigationJob = remember { AtomicReference<Job?>(null) }
    fun navigateToAddress(raw: String) {
        // Validation resolves DNS (SSRF check), which must never run on the UI thread.
        navigationJob.getAndSet(null)?.cancel()
        navigationJob.set(
            scope.launch {
                val target = withContext(Dispatchers.IO) { normalizeUserAddressInput(raw) }
                if (target == null) {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(
                        message = context.getString(R.string.browser_blocked_scheme),
                        duration = SnackbarDuration.Short,
                    )
                    return@launch
                }
                focusManager.clearFocus()
                urlFieldFocused = false
                keyboardController?.hide()
                beginPage(target)
                webViewRef.value?.loadUrl(target)
            }
        )
    }

    BackHandler(enabled = canGoBack) { webViewRef.value?.goBack() }

    DisposableEffect(Unit) {
        onDispose {
            offers.pageGeneration.incrementAndGet()
            offers.capturedAuthHeaders.clear()
            val wv = webViewRef.value
            webViewRef.value = null
            if (wv != null) {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                // Per-view pause: the process-wide timer pause would also freeze the next browser.
                wv.onPause()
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
                                toggleAdBlock()
                            }
                        ) {
                            BadgedBox(
                                badge = {
                                    if (adBlockEnabled && blockedCount > 0) {
                                        Badge { Text(if (blockedCount > 99) "99+" else "$blockedCount") }
                                    }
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
                                    if (request?.hasGesture() == true) userNavigation.set(true)
                                    // A navigation nobody tapped that lands on an ad host is a
                                    // pop-under; tabs and windows are already off.
                                    if (
                                        target != null &&
                                            adBlockEnabledRef.get() &&
                                            isPopUnder(
                                                hasGesture = request.hasGesture(),
                                                isRedirect = request.isRedirect,
                                                userStarted = userNavigation.get(),
                                            ) &&
                                            isBlockedByAdLists(
                                                url = target,
                                                host = request.url.host.orEmpty(),
                                                pageHost = browserHostOf(currentPageUrlRef.get()),
                                                isMainFrame = false,
                                            )
                                    ) {
                                        blockedCounter.incrementAndGet()
                                        return true
                                    }
                                    return !isAllowedBrowserNavigationUrl(target, resolveDns = false)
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
                                        offers.schedulePlayerProbe(view)
                                    }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    userNavigation.set(false)
                                    if (webViewRef.value !== view || view == null) return
                                    isLoading = false
                                    canGoBack = view.canGoBack()
                                    if (!isAllowedBrowserNavigationUrl(url, resolveDns = false)) return
                                    offers.schedulePlayerProbe(view)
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
                                            isBlockedByAdLists(
                                                url = reqUrl,
                                                host = request.url.host.orEmpty(),
                                                pageHost = browserHostOf(currentPageUrlRef.get()),
                                                isMainFrame = request.isForMainFrame,
                                            )
                                    ) {
                                        blockedCounter.incrementAndGet()
                                        return WebResourceResponse(
                                            "text/plain",
                                            "utf-8",
                                            ByteArrayInputStream(ByteArray(0)),
                                        )
                                    }
                                    val gen = offers.pageGeneration.get()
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
                                    if (found.isNotEmpty() && offers.pageGeneration.get() == gen) {
                                        val authHeaders = extractAuthHeaders(reqHeaders)
                                        if (authHeaders.isNotEmpty()) {
                                            for (capture in found) {
                                                if (capture.mediaKind == StreamMediaKind.PAGE) {
                                                    continue
                                                }
                                                offers.capturedAuthHeaders.putCapped(
                                                    StreamCaptureRanker.normalizeUrlKey(capture.url),
                                                    authHeaders,
                                                )
                                            }
                                        }
                                        view?.post {
                                            if (
                                                webViewRef.value !== view ||
                                                    offers.pageGeneration.get() != gen
                                            ) {
                                                return@post
                                            }
                                            offers.merge(captures)
                                            offers.probeManifests(found, gen)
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
                                        offers.onPageSignal(view, signal)
                                        return
                                    }
                                    offers.pageTitle =
                                        freshPageTitle(title, currentPageUrlRef.get(), offers.previousPageTitle)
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
                                        offers.drmDetected = true
                                    }
                                    request.deny()
                                }
                            }

                        webViewRef.value = this
                        val resumeTarget = currentPageUrl.ifBlank { initialTarget.orEmpty() }
                        if (isAllowedBrowserNavigationUrl(resumeTarget, resolveDns = false)) {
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
                        toggleAdBlock()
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
                        hasPlayer = offers.pageHasPlayer,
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
                if (opensConfigureSheet(capture)) {
                    // Same sheet as pasting the link: type, quality and speed are the user's call.
                    onConfigureDownload(capture.url)
                    return@SniffStreamSheet
                }
                scope.launch {
                    // CookieManager wants the UI thread, and this check is text-only.
                    val sessionHeaders = buildMap {
                        if (isAllowedBrowserNavigationUrl(capture.url, resolveDns = false)) {
                            runCatching { CookieManager.getInstance().getCookie(capture.url) }
                                .getOrNull()
                                ?.takeIf { it.isNotBlank() }
                                ?.let { put("Cookie", it) }
                            offers.capturedAuthHeaders[StreamCaptureRanker.normalizeUrlKey(capture.url)]?.let {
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
        EmptyState(
            icon = Icons.Outlined.Language,
            title = stringResource(R.string.browser_empty_title),
            body = stringResource(R.string.browser_empty_hint),
            extra = {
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
            },
        )
    }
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

/** Built-in hosts and paths first, then EasyList/EasyPrivacy once they are parsed. */
/** The page the user opened always loads; only what it pulls in can be blocked. */
internal fun isBlockedByAdLists(
    url: String,
    host: String,
    pageHost: String,
    isMainFrame: Boolean,
    rules: () -> AdFilterLists.Rules? = AdFilterLists::rulesOrNull,
): Boolean {
    if (isMainFrame) return false
    return SniffAdBlocker.isBlockedAdOrTrackerUrl(url) || rules()?.blocks(host, pageHost) == true
}

/**
 * A navigation counts as a pop-under only when nobody tapped it. Server redirects never carry
 * a gesture, so a redirect inside a navigation the user started is theirs too.
 */
internal fun isPopUnder(hasGesture: Boolean, isRedirect: Boolean, userStarted: Boolean): Boolean =
    !hasGesture && !(isRedirect && userStarted)

internal fun browserHostOf(url: String?): String = hostOf(url).orEmpty()

private const val MAX_AUTH_HEADER_ENTRIES = 64

/** Keeps at most [MAX_AUTH_HEADER_ENTRIES], dropping the oldest key to make room. */
private fun MutableMap<String, Map<String, String>>.putCapped(key: String, value: Map<String, String>) {
    if (size >= MAX_AUTH_HEADER_ENTRIES && key !in this) keys.firstOrNull()?.let { remove(it) }
    put(key, value)
}
