package com.sleeve.app.download.engine

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import okhttp3.Credentials

/**
 * Loopback HTTP proxy for the tools that cannot pin DNS themselves. yt-dlp,
 * aria2c and N_m3u8DL-RE have no `--resolve`, so a URL that passed the SSRF
 * check would be looked up again by the tool, and an attacker's DNS could
 * answer 127.0.0.1 the second time. Routed through here, the tool never does
 * its own lookup: every CONNECT or absolute-form request is checked with
 * [checkRemoteUrl] and dialed only to the addresses that passed.
 *
 * Proxy credentials keep other apps on the device from relaying through
 * Sleeve. User [USER_V4] limits dialing to IPv4 for Force IPv4.
 */
internal object GuardProxy {
    private const val USER_ANY = "any"
    private const val USER_V4 = "v4"
    private const val HEAD_LIMIT = 64 * 1024
    private const val HEAD_TIMEOUT_MS = 15_000
    internal const val CONNECT_BUDGET_MS = 4_000L
    // A TCP handshake on a slow mobile link can take well over a second.
    internal const val MIN_ATTEMPT_MS = 2_000L
    private const val IDLE_TIMEOUT_MS = 5 * 60_000
    private const val HEAD_END = 0x0D0A0D0A

    private val secret: String =
        ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private val workers =
        Executors.newCachedThreadPool { task ->
            Thread(task, "sleeve-guard-proxy").apply { isDaemon = true }
        }

    @Volatile private var server: ServerSocket? = null

    /** The check behind every request; tests swap it to reach a loopback server. */
    @Volatile internal var addressCheck: (String) -> RemoteUrlCheck = ::checkRemoteUrl

    /** Proxy URL for one tool run; throws [IOException] when it cannot listen. */
    fun url(ipv4Only: Boolean): String {
        val port = listen().localPort
        return "http://${if (ipv4Only) USER_V4 else USER_ANY}:$secret@127.0.0.1:$port"
    }

    /**
     * [text] with the proxy secret masked, for logging tool command lines and
     * tool output. Covers the secret itself (as in the `--proxy` URL), the
     * base64 `user:secret` pair a `Proxy-Authorization: Basic` header carries,
     * and any forwarded Authorization / Proxy-Authorization header value.
     */
    fun redact(text: String): String {
        var out = text
        for (user in listOf(USER_ANY, USER_V4)) {
            out = out.replace(Credentials.basic(user, secret).removePrefix("Basic "), "***")
        }
        out = SENSITIVE_HEADER_REGEX.replace(out) { match ->
            "${match.groupValues[1]}: ***"
        }
        return out.replace(secret, "***")
    }

    private val SENSITIVE_HEADER_REGEX =
        Regex("""(?i)\b(Authorization|Proxy-Authorization)\s*:\s*([^\r\n'"]+)""")

    /**
     * [error] with the secret masked in its message and its causes. Returns the
     * same instance when there is nothing to mask, and never touches a
     * cancellation, so type checks on cancels keep working. A
     * [YoutubeDLException] stays one: failure mapping keys off the type.
     */
    fun redactFailure(error: Throwable): Throwable {
        if (error is YoutubeDL.CanceledException || error is java.util.concurrent.CancellationException) {
            return error
        }
        val cause = error.cause
        val cleanCause = cause?.let { redactFailure(it) }
        val message = error.message
        val cleanMessage = message?.let { redact(it) }
        if (cleanMessage == message && cleanCause === cause) return error
        val clean: Throwable =
            if (error is YoutubeDLException) {
                if (cleanCause != null) YoutubeDLException(cleanMessage.orEmpty(), cleanCause)
                else YoutubeDLException(cleanMessage.orEmpty())
            } else {
                RedactedFailure(cleanMessage, cleanCause)
            }
        clean.stackTrace = error.stackTrace
        return clean
    }

    fun <T> redactResult(result: Result<T>): Result<T> =
        result.exceptionOrNull()?.let { Result.failure<T>(redactFailure(it)) } ?: result

    /** A command run's reply: out, err and the command line all pass through [redact]. */
    fun redactCommandResult(result: Result<YoutubeDLResponse>): Result<YoutubeDLResponse> =
        redactResult(result).map {
            YoutubeDLResponse(
                it.command.map { arg -> redact(arg.orEmpty()) },
                it.exitCode,
                it.elapsedTime,
                redact(it.out),
                redact(it.err),
            )
        }

    /** Stands in for a failure whose message held the proxy secret. */
    class RedactedFailure(message: String?, cause: Throwable?) : Exception(message, cause)

    @Synchronized
    private fun listen(): ServerSocket {
        server?.takeIf { !it.isClosed }?.let { return it }
        val socket = ServerSocket(0, 64, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        server = socket
        workers.execute {
            while (!socket.isClosed) {
                val client =
                    try {
                        socket.accept()
                    } catch (_: IOException) {
                        // Out of descriptors or similar: back off, keep listening.
                        Thread.sleep(50)
                        continue
                    }
                workers.execute { serve(client) }
            }
        }
        return socket
    }

    private fun serve(client: Socket) {
        client.use {
            try {
                client.soTimeout = HEAD_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val output = client.getOutputStream()
                val lines = readHead(input)?.split("\r\n")
                val requestLine = lines?.first()?.split(' ')
                if (lines == null || requestLine == null || requestLine.size != 3) {
                    return reply(output, 400, "Bad Request")
                }
                val (method, target, version) = requestLine
                val headers = lines.drop(1).filter { it.isNotEmpty() }
                val user =
                    authorizedUser(headers)
                        ?: return reply(
                            output,
                            407,
                            "Proxy Authentication Required",
                            "Proxy-Authenticate: Basic realm=\"sleeve\"\r\n",
                        )
                val tunnel = method.equals("CONNECT", ignoreCase = true)
                val url =
                    when {
                        tunnel -> "https://$target/"
                        target.startsWith("http://", ignoreCase = true) -> target
                        else -> return reply(output, 400, "Bad Request")
                    }
                val port = portOf(url, tunnel) ?: return reply(output, 400, "Bad Request")
                val check = addressCheck(url)
                when (check.verdict) {
                    RemoteUrlVerdict.UNSAFE -> return reply(output, 403, "Blocked unsafe address")
                    RemoteUrlVerdict.UNRESOLVED -> return reply(output, 502, "Unable to resolve host")
                    RemoteUrlVerdict.SAFE -> Unit
                }
                val upstream =
                    dial(check.addresses, port, ipv4Only = user == USER_V4)
                        ?: return reply(output, 502, "Connect failed")
                upstream.use {
                    if (tunnel) {
                        output.write("HTTP/1.1 200 Connection established\r\n\r\n".latin1())
                    } else {
                        upstream.getOutputStream().write(originRequest(method, url, version, headers))
                    }
                    relay(input, client, upstream)
                }
            } catch (_: IOException) {
                // Peer went away; nothing to report.
            }
        }
    }

    private fun readHead(input: InputStream): String? {
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (head.size() < HEAD_LIMIT) {
            val b = input.read()
            if (b < 0) return null
            head.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == HEAD_END) return head.toString("ISO-8859-1").dropLast(4)
        }
        return null
    }

    private fun authorizedUser(headers: List<String>): String? {
        val value =
            headers
                .firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.latin1() ?: return null
        return listOf(USER_ANY, USER_V4).firstOrNull { user ->
            MessageDigest.isEqual(value, Credentials.basic(user, secret).latin1())
        }
    }

    private fun portOf(url: String, tunnel: Boolean): Int? {
        val uri = runCatching { java.net.URL(url) }.getOrNull() ?: return null
        return when {
            uri.port in 1..65535 -> uri.port
            tunnel -> null
            else -> 80
        }
    }

    /** Family of the last address that connected; tried first next time. */
    @Volatile private var lastWorkedV4 = true

    /**
     * Dials only the checked [addresses]. The whole dial fits in [CONNECT_BUDGET_MS], under
     * yt-dlp's 5 s socket timeout, and every attempt gets at least [MIN_ATTEMPT_MS], so a slow
     * but working link connects and a dead first address still leaves room for a second.
     */
    private fun dial(addresses: List<InetAddress>, port: Int, ipv4Only: Boolean): Socket? {
        val order = dialOrder(addresses, ipv4Only, lastWorkedV4)
        val deadline = System.nanoTime() + CONNECT_BUDGET_MS * 1_000_000L
        order.forEachIndexed { i, address ->
            val remaining = (deadline - System.nanoTime()) / 1_000_000L
            val timeout = attemptTimeoutMs(remaining, order.size - i) ?: return null
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(address, port), timeout)
                lastWorkedV4 = address is Inet4Address
                return socket
            } catch (_: IOException) {
                socket.close()
            }
        }
        return null
    }

    /** Checked addresses, families alternating, the one that last worked first. */
    internal fun dialOrder(
        addresses: List<InetAddress>,
        ipv4Only: Boolean,
        preferV4: Boolean,
    ): List<InetAddress> {
        val v4 = addresses.filterIsInstance<Inet4Address>()
        val v6 = if (ipv4Only) emptyList() else addresses.filter { it !is Inet4Address }
        val (first, second) = if (preferV4) v4 to v6 else v6 to v4
        return buildList {
            for (i in 0 until maxOf(first.size, second.size)) {
                first.getOrNull(i)?.let(::add)
                second.getOrNull(i)?.let(::add)
            }
        }
    }

    /** This attempt's share of what is left, or null when the budget is spent. */
    internal fun attemptTimeoutMs(remainingMs: Long, attemptsLeft: Int): Int? {
        if (remainingMs < MIN_ATTEMPT_MS || attemptsLeft <= 0) return null
        return maxOf(MIN_ATTEMPT_MS, remainingMs / attemptsLeft).coerceAtMost(remainingMs).toInt()
    }

    /** Absolute-form request rewritten for the origin, one request per connection. */
    private fun originRequest(
        method: String,
        url: String,
        version: String,
        headers: List<String>,
    ): ByteArray {
        val afterScheme = url.substring(url.indexOf("://") + 3).substringBefore('#')
        val pathStart = afterScheme.indexOfAny(charArrayOf('/', '?'))
        val path =
            when {
                pathStart < 0 -> "/"
                afterScheme[pathStart] == '?' -> "/" + afterScheme.substring(pathStart)
                else -> afterScheme.substring(pathStart)
            }
        val hopByHop = setOf("proxy-authorization", "proxy-connection", "connection", "keep-alive")
        return buildString {
                append("$method $path $version\r\n")
                headers
                    .filter { it.substringBefore(':').trim().lowercase() !in hopByHop }
                    .forEach { append(it).append("\r\n") }
                append("Connection: close\r\n\r\n")
            }
            .latin1()
    }

    private fun relay(clientInput: InputStream, client: Socket, upstream: Socket) {
        client.soTimeout = 0
        upstream.soTimeout = IDLE_TIMEOUT_MS
        workers.execute {
            pump(clientInput, upstream.getOutputStream())
            runCatching { upstream.close() }
        }
        pump(upstream.getInputStream(), client.getOutputStream())
    }

    private fun pump(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        try {
            while (true) {
                val read = from.read(buffer)
                if (read < 0) break
                to.write(buffer, 0, read)
            }
        } catch (_: IOException) {
            // Either side closed.
        }
    }

    private fun reply(output: OutputStream, code: Int, reason: String, extra: String = "") {
        output.write(
            "HTTP/1.1 $code $reason\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n".latin1()
        )
    }

    private fun String.latin1(): ByteArray = toByteArray(Charsets.ISO_8859_1)
}
