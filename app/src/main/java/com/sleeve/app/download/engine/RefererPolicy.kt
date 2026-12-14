package com.sleeve.app.download.engine

import java.net.URI

private data class ParsedHttpUrl(
    val scheme: String,
    val host: String,
    val port: Int,
    val path: String,
) {
    val origin: String
        get() {
            val shownHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
            val defaultPort = if (scheme == "https") 443 else 80
            return if (port == defaultPort) "$scheme://$shownHost" else "$scheme://$shownHost:$port"
        }
}

private fun parseHttpUrl(raw: String): ParsedHttpUrl? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it.code == 0x7F || it == ' ' }) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return null
    val port =
        when {
            uri.port == -1 -> if (scheme == "https") 443 else 80
            uri.port in 1..65535 -> uri.port
            else -> return null
        }
    return ParsedHttpUrl(scheme = scheme, host = host, port = port, path = uri.rawPath.orEmpty())
}

private fun sameOrigin(a: ParsedHttpUrl, b: ParsedHttpUrl): Boolean =
    a.scheme == b.scheme && a.host == b.host && a.port == b.port

/**
 * The Referer an automatic probe may send, under strict-origin-when-cross-origin.
 * Same origin keeps the path; cross origin sends the origin only; an https page
 * sends nothing to an http target. Query and fragment never go out, so tokens
 * and unlisted ids in the page address stay on the device. A blank or malformed
 * Referer stays absent: nothing here invents one from the page address.
 */
internal fun refererForRequest(referer: String, targetUrl: String): String? {
    val ref = parseHttpUrl(referer) ?: return null
    val target = parseHttpUrl(targetUrl) ?: return null
    if (ref.scheme == "https" && target.scheme == "http") return null
    return if (sameOrigin(ref, target)) {
        ref.origin + ref.path.ifBlank { "/" }
    } else {
        ref.origin + "/"
    }
}

/**
 * The Referer that survives one redirect hop. A cross-origin hop, or a hop
 * down from https to http, drops it for that hop and every later one, so a
 * same-origin playlist that redirects elsewhere cannot carry the page address
 * to the new host.
 */
internal fun refererAfterRedirect(currentReferer: String?, fromUrl: String, toUrl: String): String? {
    if (currentReferer == null) return null
    val from = parseHttpUrl(fromUrl) ?: return null
    val to = parseHttpUrl(toUrl) ?: return null
    if (from.scheme == "https" && to.scheme == "http") return null
    return if (sameOrigin(from, to)) currentReferer else null
}
