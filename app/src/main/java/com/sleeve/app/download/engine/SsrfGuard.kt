package com.sleeve.app.download.engine

import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import okhttp3.Dns

/** Resolves hostnames for SSRF checks; injectable so unit tests never hit real DNS. */
internal fun interface HostResolver {
    fun resolve(host: String): Array<InetAddress>
}

/**
 * System DNS via [InetAddress.getAllByName].
 *
 * JVM unit tests set `sleeve.ssrf.testPublicDns=1` (see app/build.gradle.kts) so
 * fictional hosts like `cdn.example` resolve to a public address without the
 * network. Production builds never set that property. Tests that need a private
 * resolution pass an explicit [HostResolver] into [isSafeRemoteUrl].
 */
internal object DefaultHostResolver : HostResolver {
    private val testPublicDns: Boolean =
        System.getProperty("sleeve.ssrf.testPublicDns") == "1"

    private val testPublicAddress: InetAddress =
        InetAddress.getByAddress("ssrf.test.", byteArrayOf(1, 1, 1, 1))

    override fun resolve(host: String): Array<InetAddress> =
        if (testPublicDns) arrayOf(testPublicAddress) else InetAddress.getAllByName(host)
}

/** True when [address] is loopback, link-local, private, CGNAT, metadata, or similarly unsafe. */
internal fun isBlockedInetAddress(address: InetAddress): Boolean {
    val bytes = address.address
    return when (bytes.size) {
        4 ->
            isBlockedIpv4(
                bytes[0].toInt() and 0xFF,
                bytes[1].toInt() and 0xFF,
                bytes[2].toInt() and 0xFF,
                bytes[3].toInt() and 0xFF,
            )
        16 -> isBlockedIpv6(bytes)
        else -> true
    }
}

/**
 * OkHttp DNS that refuses blocked addresses on every lookup. OkHttp connects using
 * these addresses directly (no second lookup), which closes the classic DNS-rebinding
 * window between "check" and "connect".
 */
internal class SsrfAwareDns(
    private val delegate: HostResolver = DefaultHostResolver,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addrs =
            runCatching { delegate.resolve(hostname).toList() }
                .getOrElse { throw UnknownHostException("SSRF DNS failed for $hostname") }
        if (addrs.isEmpty() || addrs.any(::isBlockedInetAddress)) {
            throw UnknownHostException("SSRF blocked host: $hostname")
        }
        return addrs
    }
}

/**
 * Result of opening a pinned connection. [UNRESOLVED] means DNS failed after a
 * shape-safe URL — callers should treat that as a network/fallback case, not SSRF.
 */
internal sealed class SsrfConnectResult {
    data class Opened(val connection: HttpURLConnection) : SsrfConnectResult()

    data object Unsafe : SsrfConnectResult()

    data object Unresolved : SsrfConnectResult()
}

/**
 * Opens an HTTP(S) connection after resolving [url] and confirming every address is
 * public. The TCP peer is the validated IP (Host / SNI still use the original name),
 * so a DNS rebinding race cannot steer the socket at a private target after the check.
 *
 * Uses [URL] (not [URI]) so characters like `|` in the path/query that java.net.URL
 * accepts are not falsely rejected after [isSafeRemoteUrl] already allowed them.
 */
internal fun openSsrfPinnedHttpUrlConnection(
    url: String,
    resolver: HostResolver = DefaultHostResolver,
): HttpURLConnection? =
    when (val result = openSsrfPinnedHttpUrlConnectionResult(url, resolver)) {
        is SsrfConnectResult.Opened -> result.connection
        SsrfConnectResult.Unsafe,
        SsrfConnectResult.Unresolved -> null
    }

internal fun openSsrfPinnedHttpUrlConnectionResult(
    url: String,
    resolver: HostResolver = DefaultHostResolver,
): SsrfConnectResult {
    when (evaluateRemoteUrl(url, resolver, resolveDns = true)) {
        RemoteUrlVerdict.UNSAFE -> return SsrfConnectResult.Unsafe
        RemoteUrlVerdict.UNRESOLVED -> return SsrfConnectResult.Unresolved
        RemoteUrlVerdict.SAFE -> Unit
    }

    // Prefer URL over URI: URI rejects legal URL characters (e.g. '|') that URL allows.
    val parsed = runCatching { URL(url) }.getOrNull() ?: return SsrfConnectResult.Unsafe
    val host = parsed.host?.takeIf { it.isNotEmpty() } ?: return SsrfConnectResult.Unsafe
    val scheme = parsed.protocol?.lowercase() ?: return SsrfConnectResult.Unsafe
    if (scheme != "http" && scheme != "https") return SsrfConnectResult.Unsafe
    val port = parsed.port
    val path =
        buildString {
            append(parsed.path?.ifEmpty { "/" } ?: "/")
            if (!parsed.query.isNullOrEmpty()) {
                append('?').append(parsed.query)
            }
        }

    val lower = host.lowercase()
    val isIpv6Literal = lower.startsWith("[") || ':' in lower
    val ipv4Labels = lower.split('.')
    val isIpv4Literal =
        !isIpv6Literal &&
            ipv4Labels.size == 4 &&
            ipv4Labels.all { label ->
                label.isNotEmpty() &&
                    label.length <= 3 &&
                    label.all { it in '0'..'9' } &&
                    label.toIntOrNull() in 0..255
            }
    if (isIpv4Literal || isIpv6Literal) {
        return SsrfConnectResult.Opened(URL(url).openConnection() as HttpURLConnection)
    }

    val addrs = runCatching { resolver.resolve(lower.trimEnd('.')) }.getOrNull()
    if (addrs == null || addrs.isEmpty()) return SsrfConnectResult.Unresolved
    if (addrs.any(::isBlockedInetAddress)) return SsrfConnectResult.Unsafe
    val chosen = addrs.first()
    val literal =
        when (chosen) {
            is Inet6Address -> {
                val ha = chosen.hostAddress ?: return SsrfConnectResult.Unsafe
                "[${ha.substringBefore('%')}]"
            }
            is Inet4Address -> chosen.hostAddress ?: return SsrfConnectResult.Unsafe
            else -> return SsrfConnectResult.Unsafe
        }
    val authority = if (port != -1) "$literal:$port" else literal
    val pinned = "$scheme://$authority$path"
    val conn = URL(pinned).openConnection() as HttpURLConnection
    // Omit the default port from Host (RFC 7230); keep brackets for raw IPv6 names.
    val defaultPort = if (scheme == "https") 443 else 80
    val hostForHeader =
        if (':' in host && !host.startsWith("[")) "[$host]" else host
    val hostHeader =
        if (port != -1 && port != defaultPort) "$hostForHeader:$port" else hostForHeader
    conn.setRequestProperty("Host", hostHeader)
    if (conn is HttpsURLConnection) {
        val defaultFactory =
            conn.sslSocketFactory ?: HttpsURLConnection.getDefaultSSLSocketFactory()
        conn.sslSocketFactory = SniSslSocketFactory(host, defaultFactory)
        val defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        conn.hostnameVerifier =
            javax.net.ssl.HostnameVerifier { _, session -> defaultVerifier.verify(host, session) }
    }
    return SsrfConnectResult.Opened(conn)
}

/** SSLSocketFactory that sets SNI to [hostname] even when connecting by IP. */
private class SniSslSocketFactory(
    private val hostname: String,
    private val delegate: SSLSocketFactory,
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(
        s: java.net.Socket?,
        host: String?,
        port: Int,
        autoClose: Boolean,
    ): java.net.Socket = configure(delegate.createSocket(s, hostname, port, autoClose) as SSLSocket)

    override fun createSocket(host: String?, port: Int): java.net.Socket =
        configure(delegate.createSocket(host, port) as SSLSocket)

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): java.net.Socket =
        configure(delegate.createSocket(host, port, localHost, localPort) as SSLSocket)

    override fun createSocket(host: InetAddress?, port: Int): java.net.Socket =
        configure(delegate.createSocket(host, port) as SSLSocket)

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): java.net.Socket =
        configure(delegate.createSocket(address, port, localAddress, localPort) as SSLSocket)

    private fun configure(socket: SSLSocket): SSLSocket {
        val params = socket.sslParameters
        params.serverNames = listOf(SNIHostName(hostname))
        socket.sslParameters = params
        return socket
    }
}
