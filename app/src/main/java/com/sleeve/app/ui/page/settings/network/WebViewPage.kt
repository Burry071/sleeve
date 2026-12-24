package com.sleeve.app.ui.page.settings.network

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.accompanist.web.AccompanistWebChromeClient
import com.google.accompanist.web.AccompanistWebViewClient
import com.google.accompanist.web.WebView
import com.google.accompanist.web.rememberWebViewState
import com.sleeve.app.R
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.PreferenceUtil.updateString
import com.sleeve.app.util.USER_AGENT_STRING
import com.sleeve.app.util.connectWithDelimiter
import java.net.URI

private val ALLOWED_WEBVIEW_SCHEMES = setOf("http", "https")

internal val OAUTH_ALLOWED_HOSTS: Set<String> =
    setOf(
        "accounts.google.com",
        "consent.youtube.com",
        "accounts.youtube.com",
        "myaccount.google.com",
        "consent.google.com",
        "www.google.com",
        "google.com",
    )

internal fun isAllowedWebViewScheme(scheme: String?): Boolean =
    scheme?.lowercase() in ALLOWED_WEBVIEW_SCHEMES

internal fun isAllowedWebViewUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val trimmed = url.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return false
    val scheme = trimmed.substring(0, schemeEnd)
    return isAllowedWebViewScheme(scheme)
}

internal fun isValidCookieProfileUrl(url: String?): Boolean {
    val trimmed = url?.trim() ?: return false
    val uri = runCatching { URI.create(trimmed) }.getOrNull() ?: return false
    if (!isAllowedWebViewScheme(uri.scheme)) return false
    val host = uri.host ?: return false
    return host.isNotBlank() && host.none { it.isWhitespace() }
}

internal fun isAllowedWebViewHost(host: String?, profileHost: String?): Boolean {
    val normalizedHost = host?.trim()?.lowercase()?.trimEnd('.') ?: return false
    if (normalizedHost.isBlank()) return false
    val normalizedProfile = profileHost?.trim()?.lowercase()?.trimEnd('.')
    if (
        !normalizedProfile.isNullOrBlank() &&
        (normalizedHost == normalizedProfile || normalizedHost.endsWith(".$normalizedProfile"))
    ) return true
    return normalizedHost in OAUTH_ALLOWED_HOSTS
}

internal fun webViewTitle(
    pageTitle: String?,
    url: String?,
    loadingLabel: String = "Loading…",
): String {
    val title = pageTitle?.trim()
    if (!title.isNullOrBlank() && !title.equals("null", ignoreCase = true)) return title
    val host = url?.let { runCatching { URI.create(it).host }.getOrNull() }
    return host?.takeIf { it.isNotBlank() } ?: loadingLabel
}

data class Cookie(
    val domain: String = "",
    val name: String = "",
    val value: String = "",
    val includeSubdomains: Boolean = true,
    val path: String = "/",
    val secure: Boolean = true,
    val expiry: Long = 0L,
) {
    constructor(
        url: String,
        name: String,
        value: String,
    ) : this(domain = url.toDomain(), name = name, value = value)

    fun toNetscapeCookieString(): String {
        return connectWithDelimiter(
            domain,
            includeSubdomains.toString().uppercase(),
            path,
            secure.toString().uppercase(),
            expiry.toString(),
            name,
            value,
            delimiter = "\u0009",
        )
    }
}

private val domainRegex = Regex("""http(s)?://(\w*(www|m|account|sso))?|/.*""")

private fun String.toDomain(): String {
    return this.replace(domainRegex, "")
}

private fun makeCookie(url: String, cookieString: String): Cookie {
    cookieString.split("=").run {
        return Cookie(url = url, name = first(), value = last())
    }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebViewPage(cookiesViewModel: CookiesViewModel, onDismissRequest: () -> Unit) {

    val state by cookiesViewModel.stateFlow.collectAsStateWithLifecycle()

    val cookieManager = CookieManager.getInstance()
    val cookieSet = remember { mutableSetOf<Cookie>() }
    val websiteUrl =
        state.editingCookieProfile.url.trim().takeIf { isValidCookieProfileUrl(it) } ?: "about:blank"
    val profileHost =
        websiteUrl.takeIf { it != "about:blank" }?.let {
            runCatching { URI.create(it).host }.getOrNull()
        }
    val webViewState = rememberWebViewState(websiteUrl)

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        webViewTitle(
                            webViewState.pageTitle,
                            websiteUrl,
                            stringResource(R.string.cookie_page_loading),
                        ),
                        maxLines = 1,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { onDismissRequest() }) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            stringResource(id = androidx.appcompat.R.string.abc_action_mode_done),
                        )
                    }
                },
                actions = {
                    TextButton(onClick = onDismissRequest) {
                        Text(
                            text =
                                stringResource(id = androidx.appcompat.R.string.abc_action_mode_done)
                        )
                    }
                },
            )
        },
    ) { paddingValues ->
        val webViewClient = remember {
            object : AccompanistWebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    super.onPageFinished(view, url)
                    if (url.isNullOrEmpty()) return
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    return if (
                        isAllowedWebViewScheme(request?.url?.scheme) &&
                        isAllowedWebViewHost(request?.url?.host, profileHost)
                    ) super.shouldOverrideUrlLoading(view, request)
                    else true
                }
            }
        }
        val webViewChromeClient = remember { object : AccompanistWebChromeClient() {} }
        WebView(
            state = webViewState,
            client = webViewClient,
            chromeClient = webViewChromeClient,
            modifier = Modifier.padding(paddingValues).fillMaxSize(),
            captureBackPresses = true,
            factory = { context ->
                WebView(context).apply {
                    settings.run {
                        javaScriptCanOpenWindowsAutomatically = false
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        setSupportMultipleWindows(false)
                    }
                    cookieManager.setAcceptThirdPartyCookies(this, true)
                    DownloadUtil.sanitizeUserAgentHeader(settings.userAgentString.orEmpty())
                        .takeIf { it.isNotEmpty() }
                        ?.let { USER_AGENT_STRING.updateString(it) }
                }
            },
        )
    }
}
