package com.sleeve.app.download.engine

import android.os.Build
import android.util.Log
import com.sleeve.app.App
import com.sleeve.app.util.DirectMediaRules
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.FileIdentity
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.isYouTubeUrl
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient

/**
 * Transfer lanes keep the façade's log tag: device notes and bug reports quote
 * `DownloadUtil` lines, and those must keep matching after the split.
 */
internal const val TRANSFER_TAG = "DownloadUtil"

/**
 * Extraction rungs, cheapest first. yt-dlp's own client selection needs no JS
 * runtime and is not the set a bot check recognises; the TV/embedded pair
 * shares a challenge path with the web player, and visionOS is the quiet one.
 */
internal val YOUTUBE_CLIENT_LADDER: List<String?> =
    listOf(null, "tv,web_embedded", "visionos")

/** The winning rung first (it may be null), then every rung not yet tried. */
internal fun downloadClientLadder(recorded: String?, hasRecordedWin: Boolean): List<String?> =
    if (hasRecordedWin) listOf(recorded) + YOUTUBE_CLIENT_LADDER.filter { it != recorded }
    else YOUTUBE_CLIENT_LADDER

/** Only YouTube understands the client sets; other extractors keep yt-dlp's own. */
internal fun extractionLadder(url: String, recorded: String?, hasRecordedWin: Boolean): List<String?> =
    if (isYouTubeUrl(url)) downloadClientLadder(recorded, hasRecordedWin)
    else listOf(null)

/** Client set that last won extraction, per task key (YouTube ladder). */
internal object ExtractionClients {
    /** A null win (yt-dlp's default set) needs a value in the map to be remembered. */
    private const val DEFAULT_CLIENT = "\u0000"

    private val wins = ConcurrentHashMap<String, String>()

    fun record(taskKey: String, clients: String?) {
        wins[taskKey] = clients ?: DEFAULT_CLIENT
    }

    fun get(taskKey: String): String? = wins[taskKey]?.takeIf { it != DEFAULT_CLIENT }

    /** True once any rung won, including the null one. */
    fun hasWin(taskKey: String): Boolean = wins.containsKey(taskKey)

    fun clear(taskKey: String) {
        wins.remove(taskKey)
    }
}

private val NUMERIC_LABEL_RE = Regex("^(?:\\d+|0[xX][0-9a-fA-F]+)$")

/** Resolves hostnames for SSRF checks; tests swap this to fake DNS answers. */
fun interface HostAddressResolver {
    fun resolve(hostname: String): List<InetAddress>
}

/** Process-wide DNS hook used by [isSafeRemoteUrl] and [SsrfFilteringDns]. */
internal object SsrfDns {
    @Volatile
    var resolver: HostAddressResolver =
        HostAddressResolver { host -> InetAddress.getAllByName(host).toList() }

    inline fun <T> withResolver(resolver: HostAddressResolver, block: () -> T): T {
        val previous = this.resolver
        this.resolver = resolver
        return try {
            block()
        } finally {
            this.resolver = previous
        }
    }
}

/**
 * Thrown when a resolved address is loopback/private/link-local/metadata.
 * A dedicated type (not a message prefix) so callers can tell a real SSRF
 * block apart from a plain DNS miss even after OkHttp wraps the failure.
 */
internal class SsrfBlockedException(val host: String) :
    UnknownHostException("SSRF blocked host: $host")

/**
 * OkHttp Dns that re-checks every lookup against the SSRF address blocklist.
 * Use on production probe/download clients so a DNS rebind between the URL
 * pre-check and connect cannot land on loopback/private/metadata IPs.
 *
 * OkHttp only dials the addresses this returns (trying each in turn), so a
 * clean answer here pins the socket; nothing re-resolves behind our back.
 * DNS failures stay plain [UnknownHostException]s (a network error), and only
 * a private answer becomes [SsrfBlockedException].
 */
internal object SsrfFilteringDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses =
            try {
                SsrfDns.resolver.resolve(hostname)
            } catch (e: UnknownHostException) {
                throw e
            } catch (t: Throwable) {
                throw UnknownHostException("Unable to resolve host \"$hostname\": ${t.message}")
            }
        if (addresses.isEmpty()) {
            throw UnknownHostException("Unable to resolve host \"$hostname\": no addresses")
        }
        if (addresses.any { !isSafeInetAddress(it) }) {
            throw SsrfBlockedException(hostname)
        }
        return addresses
    }
}

/** Shared OkHttp client for SSRF-safe probes (no automatic redirects). */
internal val ssrfSafeHttpClient: OkHttpClient =
    OkHttpClient.Builder()
        .dns(SsrfFilteringDns)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(16, TimeUnit.SECONDS)
        .build()

/**
 * Probe client without connect-time SSRF DNS filtering. Unit tests that inject
 * a permissive [isAllowedInitialUrl] (e.g. MiniHttpServer on loopback) pass
 * `enforceSsrfDnsOnConnect = false` so the socket can still connect; production
 * paths keep the default and use [ssrfSafeHttpClient].
 */
internal val permissiveProbeHttpClient: OkHttpClient =
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(16, TimeUnit.SECONDS)
        .build()

/**
 * Prefer an explicit [enforceSsrfDnsOnConnect] flag over comparing function
 * references with `=== ::isSafeRemoteUrl`: on Kotlin 2.0.20 each `::` can be a
 * distinct object, so identity checks silently skip [SsrfFilteringDns].
 */
internal fun probeHttpClient(enforceSsrfDnsOnConnect: Boolean): OkHttpClient =
    if (enforceSsrfDnsOnConnect) ssrfSafeHttpClient else permissiveProbeHttpClient

/**
 * Resolves a redirect `Location` against [base] the way HTTP clients do.
 * `java.net.URL` accepts characters `URI` rejects (`|`, raw non-ASCII in
 * signed CDN query strings), so a valid redirect is not mistaken for an SSRF
 * block. The result still goes through the SSRF check before it is fetched.
 */
internal fun resolveHttpRedirect(base: String, location: String): String? =
    runCatching { java.net.URL(java.net.URL(base), location).toString() }.getOrNull()

/**
 * True when [error], any cause, or any suppressed exception is a
 * [SsrfBlockedException]. OkHttp wraps [Dns.lookup] failures (and may attach
 * per-route failures as suppressed), so this walks the whole graph by type —
 * never by message text.
 */
internal fun isSsrfBlockedException(error: Throwable?): Boolean {
    if (error == null) return false
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    val pending = ArrayDeque<Throwable>()
    pending.add(error)
    while (pending.isNotEmpty() && seen.size < 32) {
        val current = pending.removeFirst()
        if (!seen.add(current)) continue
        if (current is SsrfBlockedException) return true
        current.cause?.let(pending::add)
        current.suppressed.forEach(pending::add)
    }
    return false
}

/**
 * True when [error] (or a cause/suppressed exception) is a DNS failure that is
 * not an SSRF block: the host could not be resolved. Callers must stop on this
 * (retryable network error) rather than hand the URL to an unpinned client.
 */
internal fun isDnsFailureException(error: Throwable?): Boolean {
    if (error == null) return false
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    val pending = ArrayDeque<Throwable>()
    pending.add(error)
    while (pending.isNotEmpty() && seen.size < 32) {
        val current = pending.removeFirst()
        if (!seen.add(current)) continue
        if (current is UnknownHostException && current !is SsrfBlockedException) return true
        current.cause?.let(pending::add)
        current.suppressed.forEach(pending::add)
    }
    return false
}

/** Host part of [url] for error messages; empty when it cannot be parsed. */
internal fun hostOfUrl(url: String): String =
    runCatching { java.net.URL(url).host }.getOrNull().orEmpty()

/**
 * Outcome of the SSRF URL check. [UNRESOLVED] means the URL text is fine but
 * DNS failed or answered nothing — a network problem, not an attack, so
 * callers must not report it as an SSRF block. It is still not safe: callers
 * must stop with a retryable "Unable to resolve host" error and never hand the
 * URL to yt-dlp, which would resolve it again with no address pin.
 */
internal enum class RemoteUrlVerdict {
    SAFE,
    UNSAFE,
    UNRESOLVED,
}

/**
 * Strict boolean form of [evaluateRemoteUrl]: only [RemoteUrlVerdict.SAFE]
 * passes, so an unresolved host never counts as safe for handoffs.
 */
internal fun isSafeRemoteUrl(url: String): Boolean =
    evaluateRemoteUrl(url) == RemoteUrlVerdict.SAFE

/** Shared with the direct-lane resolvers: page content decides what gets fetched. */
internal fun evaluateRemoteUrl(url: String): RemoteUrlVerdict = checkRemoteUrl(url).verdict

/**
 * A [RemoteUrlVerdict] plus, when it is [RemoteUrlVerdict.SAFE], the exact
 * addresses that passed. Dialing only these is what pins a connection.
 */
internal data class RemoteUrlCheck(
    val verdict: RemoteUrlVerdict,
    val addresses: List<InetAddress> = emptyList(),
)

private val UNSAFE_CHECK = RemoteUrlCheck(RemoteUrlVerdict.UNSAFE)
private val UNRESOLVED_CHECK = RemoteUrlCheck(RemoteUrlVerdict.UNRESOLVED)

/**
 * [resolveDns] = false skips only the hostname lookup, so a public-looking hostname passes on text
 * alone. It exists for UI-thread callers that must not touch the network; every actual request is
 * still checked with DNS on a background thread.
 */
internal fun checkRemoteUrl(url: String, resolveDns: Boolean = true): RemoteUrlCheck {
    if (url.isBlank()) return UNSAFE_CHECK
    if (url.any { it.code < 0x20 || it.code == 0x7F }) return UNSAFE_CHECK

    val schemeEnd = url.indexOf("://")
    if (schemeEnd <= 0) return UNSAFE_CHECK
    val scheme = url.substring(0, schemeEnd).lowercase()
    if (scheme != "http" && scheme != "https") return UNSAFE_CHECK

    val afterScheme = url.substring(schemeEnd + 3)
    val authEnd =
        afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
            if (it == -1) afterScheme.length else it
        }
    val authority = afterScheme.substring(0, authEnd)
    // Reject empty authority, userinfo ("user@host"), or backslash parser tricks.
    if (authority.isEmpty() || '@' in authority || '\\' in authority) return UNSAFE_CHECK

    val uri = runCatching { URI("$scheme://$authority") }.getOrNull() ?: return UNSAFE_CHECK
    if (uri.scheme != scheme || uri.rawUserInfo != null || uri.rawAuthority != authority) {
        return UNSAFE_CHECK
    }
    val rawHost = uri.host ?: return UNSAFE_CHECK
    if (uri.port == 0 || uri.port > 65535) return UNSAFE_CHECK

    val lower = rawHost.lowercase()
    val startsBracket = lower.startsWith("[")
    val endsBracket = lower.endsWith("]")
    if (startsBracket != endsBracket) return UNSAFE_CHECK

    if (startsBracket || ':' in lower) {
        val ipv6Literal =
            (if (startsBracket) lower.substring(1, lower.length - 1) else lower)
                .substringBefore('%')
        val bytes = parseIpv6Bytes(ipv6Literal) ?: return UNSAFE_CHECK
        if (isBlockedIpv6(bytes)) return UNSAFE_CHECK
        return RemoteUrlCheck(RemoteUrlVerdict.SAFE, listOf(InetAddress.getByAddress(bytes)))
    }

    val host = lower.trimEnd('.')
    if (host.isEmpty()) return UNSAFE_CHECK
    if (
        host == "localhost" ||
            host == "local" ||
            host == "ip6-localhost" ||
            host == "ip6-loopback" ||
            host == "metadata.google.internal" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local")
    ) {
        return UNSAFE_CHECK
    }

    val labels = host.split('.')
    if (labels.any { it.isEmpty() }) return UNSAFE_CHECK

    // Any numeric-only hostname (canonical dotted-quad IPv4 or alternative
    // inet_aton encodings like decimal 2130706433, hex 0x7f000001, octal
    // 0177.0.0.1, shorthand 127.1) is handled strictly without DNS.
    if (labels.all { NUMERIC_LABEL_RE.matches(it) }) {
        val quad = parseCanonicalIpv4(labels) ?: return UNSAFE_CHECK
        if (isBlockedIpv4(quad[0], quad[1], quad[2], quad[3])) return UNSAFE_CHECK
        val raw = ByteArray(4) { quad[it].toByte() }
        return RemoteUrlCheck(RemoteUrlVerdict.SAFE, listOf(InetAddress.getByAddress(raw)))
    }

    // Reject single-label hostnames (e.g. "intranet", "metadata", "redis") and
    // all-numeric TLDs which are invalid on public DNS.
    if (labels.size < 2) return UNSAFE_CHECK
    if (NUMERIC_LABEL_RE.matches(labels.last())) return UNSAFE_CHECK

    if (!resolveDns) return RemoteUrlCheck(RemoteUrlVerdict.SAFE)
    // Hostname text looked public — resolve and validate every address so a
    // DNS name pointing at loopback/private/CGNAT/metadata cannot slip through.
    val addresses =
        try {
            SsrfDns.resolver.resolve(host)
        } catch (_: Throwable) {
            // DNS blip / NXDOMAIN / offline: not an attack. Strict callers
            // still refuse it via [isSafeRemoteUrl]; probes report it as a
            // network failure instead of an SSRF block.
            return UNRESOLVED_CHECK
        }
    if (addresses.isEmpty()) return UNRESOLVED_CHECK
    if (!addresses.all { isSafeInetAddress(it) }) return UNSAFE_CHECK
    return RemoteUrlCheck(RemoteUrlVerdict.SAFE, addresses)
}

/** True when [address] is neither loopback/private/link-local/CGNAT/metadata nor multicast. */
internal fun isSafeInetAddress(address: InetAddress): Boolean {
    if (
        address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isMulticastAddress
    ) {
        return false
    }
    val bytes = address.address ?: return false
    return when (bytes.size) {
        4 ->
            !isBlockedIpv4(
                bytes[0].toInt() and 0xFF,
                bytes[1].toInt() and 0xFF,
                bytes[2].toInt() and 0xFF,
                bytes[3].toInt() and 0xFF,
            )
        16 -> !isBlockedIpv6(bytes)
        else -> false
    }
}

/** Parses strict canonical dotted-quad IPv4 (no leading-zero octal, no hex, no shorthand). */
private fun parseCanonicalIpv4(labels: List<String>): IntArray? {
    if (labels.size != 4) return null
    val out = IntArray(4)
    for (i in 0 until 4) {
        val part = labels[i]
        if (part.isEmpty() || part.length > 3) return null
        if (part.length > 1 && part[0] == '0') return null
        if (!part.all { it in '0'..'9' }) return null
        val value = part.toIntOrNull() ?: return null
        if (value !in 0..255) return null
        out[i] = value
    }
    return out
}

private fun isBlockedIpv4(a: Int, b: Int, c: Int, d: Int): Boolean =
    a == 0 || // 0.0.0.0/8 unspecified
        a == 10 || // 10.0.0.0/8 private
        (a == 100 && b in 64..127) || // 100.64.0.0/10 carrier-grade NAT
        a == 127 || // 127.0.0.0/8 loopback
        (a == 169 && b == 254) || // 169.254.0.0/16 link-local / cloud metadata
        (a == 172 && b in 16..31) || // 172.16.0.0/12 private
        (a == 192 && b == 0 && c == 0) || // 192.0.0.0/24 IETF protocol assignments
        (a == 192 && b == 168) || // 192.168.0.0/16 private
        (a == 198 && b in 18..19) || // 198.18.0.0/15 benchmarking
        a >= 224 // 224.0.0.0/4 multicast, 240.0.0.0/4 reserved, 255.255.255.255 broadcast

/** Pure, zero-DNS parser for IPv6 literals (including embedded IPv4 tails). */
private fun parseIpv6Bytes(raw: String): ByteArray? {
    if (raw.isEmpty() || ":::" in raw) return null
    val normalized =
        if ('.' in raw) {
            val lastColon = raw.lastIndexOf(':')
            if (lastColon == -1) return null
            val prefix = raw.substring(0, lastColon + 1)
            val v4 = parseCanonicalIpv4(raw.substring(lastColon + 1).split('.')) ?: return null
            val hi = (v4[0] shl 8) or v4[1]
            val lo = (v4[2] shl 8) or v4[3]
            "$prefix${hi.toString(16)}:${lo.toString(16)}"
        } else {
            raw
        }

    val halves = normalized.split("::")
    if (halves.size > 2) return null
    val groups =
        if (halves.size == 1) {
            val parts = normalized.split(':')
            if (parts.size != 8) return null
            parts
        } else {
            val left = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
            val right = if (halves[1].isEmpty()) emptyList() else halves[1].split(':')
            val missing = 8 - (left.size + right.size)
            if (missing < 1) return null
            left + List(missing) { "0" } + right
        }

    val bytes = ByteArray(16)
    for (i in 0 until 8) {
        val g = groups[i]
        if (g.length !in 1..4) return null
        if (!g.all { it in '0'..'9' || it in 'a'..'f' }) return null
        val value = g.toInt(16)
        bytes[i * 2] = (value ushr 8).toByte()
        bytes[i * 2 + 1] = (value and 0xFF).toByte()
    }
    return bytes
}

private fun isBlockedIpv6(b: ByteArray): Boolean {
    val allZero = b.all { it == 0.toByte() }
    if (allZero) return true // :: unspecified

    val isLoopback = (0 until 15).all { b[it] == 0.toByte() } && b[15] == 1.toByte()
    if (isLoopback) return true // ::1 loopback

    val b0 = b[0].toInt() and 0xFF
    val b1 = b[1].toInt() and 0xFF
    if ((b0 and 0xFE) == 0xFC) return true // fc00::/7 unique local (private)
    if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 link-local
    if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true // fec0::/10 site-local
    if (b0 == 0xFF) return true // ff00::/8 multicast

    // ::ffff:0:0/96 IPv4-mapped IPv6
    val isV4Mapped =
        (0 until 10).all { b[it] == 0.toByte() } &&
            b[10] == 0xFF.toByte() &&
            b[11] == 0xFF.toByte()
    if (isV4Mapped) {
        return isBlockedIpv4(
            b[12].toInt() and 0xFF,
            b[13].toInt() and 0xFF,
            b[14].toInt() and 0xFF,
            b[15].toInt() and 0xFF,
        )
    }

    // ::ffff:0:0:0/96 IPv4-translated: never routed on a phone, and Python
    // counts all of ::/8 as reserved, so both sides refuse the whole range.
    val isV4Translated =
        (0 until 8).all { b[it] == 0.toByte() } &&
            b[8] == 0xFF.toByte() &&
            b[9] == 0xFF.toByte() &&
            b[10] == 0.toByte() &&
            b[11] == 0.toByte()
    if (isV4Translated) return true

    // ::/96 deprecated IPv4-compatible IPv6
    val isV4Compatible = (0 until 12).all { b[it] == 0.toByte() }
    if (isV4Compatible) {
        return isBlockedIpv4(
            b[12].toInt() and 0xFF,
            b[13].toInt() and 0xFF,
            b[14].toInt() and 0xFF,
            b[15].toInt() and 0xFF,
        )
    }

    // 64:ff9b::/96 NAT64 well-known prefix
    val isNat64 =
        b0 == 0x00 &&
            b1 == 0x64 &&
            (b[2].toInt() and 0xFF) == 0xFF &&
            (b[3].toInt() and 0xFF) == 0x9B &&
            (4 until 12).all { b[it] == 0.toByte() }
    if (isNat64) {
        return isBlockedIpv4(
            b[12].toInt() and 0xFF,
            b[13].toInt() and 0xFF,
            b[14].toInt() and 0xFF,
            b[15].toInt() and 0xFF,
        )
    }

    // 2001::/32 Teredo: Python's ipaddress counts it as non-global, so the
    // Ghost pin refuses it too.
    if (b0 == 0x20 && b1 == 0x01 && b[2] == 0.toByte() && b[3] == 0.toByte()) return true

    // 2002::/16 6to4 embeds IPv4 in bytes 2..5
    if (b0 == 0x20 && b1 == 0x02) {
        return isBlockedIpv4(
            b[2].toInt() and 0xFF,
            b[3].toInt() and 0xFF,
            b[4].toInt() and 0xFF,
            b[5].toInt() and 0xFF,
        )
    }

    return false
}

private val ELF_MACHINES =
    mapOf(
        "arm64-v8a" to 183L, // EM_AARCH64
        "x86_64" to 62L, // EM_X86_64
    )

/** True when the bundled ELF binary matches one of the device's ABIs. */
internal fun canExecuteElf(file: File): Boolean {
    if (!file.exists()) return false
    return runCatching {
        val header = ByteArray(20)
        val read =
            file.inputStream().use { input ->
                var offset = 0
                while (offset < header.size) {
                    val n = input.read(header, offset, header.size - offset)
                    if (n < 0) break
                    offset += n
                }
                offset
            }
        if (read < 20 || header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte())
            return false
        val machine = ((header[19].toLong() and 0xFF) shl 8) or (header[18].toLong() and 0xFF)
        val abi =
            Build.SUPPORTED_ABIS.firstOrNull { ELF_MACHINES.containsKey(it) }
                ?: return false
        ELF_MACHINES[abi] == machine
    }.getOrDefault(false)
}

internal fun nativeBinary(name: String): File? {
    val dir = App.context.applicationInfo.nativeLibraryDir ?: return null
    val f = File(dir, name)
    return if (f.exists()) f else null
}

/**
 * First free "name.ext", "name (1).ext", … inside [dir]. Files under
 * Download/Sleeve survive re-installs, and a name owned by another app UID
 * cannot be replaced (EPERM), so never plan to overwrite one.
 */
internal fun uniqueFileName(dir: String, name: String): String {
    if (!File(dir, name).exists()) return name
    val stem = name.substringBeforeLast('.', name)
    val suffix = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
    var index = 1
    while (true) {
        val candidate = "$stem ($index)$suffix"
        if (!File(dir, candidate).exists()) return candidate
        index++
    }
}

/**
 * Best-effort metadata embed for engine-transferred files, restoring the
 * embedMetadata post-processing the stock yt-dlp path would have run.
 * Stream-copies (-c copy) so the transfer bytes are untouched; any ffmpeg
 * failure keeps the original file.
 */
internal fun shouldEmbedMetadataForFile(fileName: String): Boolean =
    !DirectMediaRules.isDirectImageUrl(fileName)

internal fun embedMetadataWithFfmpeg(
    filePath: String,
    videoInfo: VideoInfo,
    preferences: DownloadUtil.DownloadPreferences,
): Boolean =
    embedMetadataWithFfmpegImpl(
        filePath = filePath,
        videoInfo = videoInfo,
        preferences = preferences,
        nativeLibDir = App.context.applicationInfo.nativeLibraryDir?.let(::File),
        libraryPath = ffmpegLibraryPath(App.context.noBackupFilesDir),
        logWarn = { msg -> Log.w(TRANSFER_TAG, msg) },
        logInfo = { msg -> Log.i(TRANSFER_TAG, msg) },
    )

internal fun embedMetadataWithFfmpegImpl(
    filePath: String,
    videoInfo: VideoInfo,
    preferences: DownloadUtil.DownloadPreferences,
    nativeLibDir: File?,
    libraryPath: String,
    logWarn: (String) -> Unit = {},
    logInfo: (String) -> Unit = {},
    pageSizeBytes: Long? = systemPageSizeBytes(),
): Boolean {
    val inFile = File(filePath)
    if (!shouldEmbedMetadataForFile(inFile.name)) return true
    // Starting the bundled ffmpeg on a 16 KB page device dies in the dynamic
    // linker (the packaged webp libraries are 0x1000-aligned), so skip it and
    // let callers attach the existing "metadata not embedded" note.
    if (is16KbPageSize(pageSizeBytes)) {
        logWarn("ffmpeg: metadata embedding skipped on a 16 KB page-size device")
        return false
    }
    val ffmpeg =
        nativeLibDir?.let { File(it, "libffmpeg.so") }?.takeIf { it.exists() }
            ?: run {
                logWarn("ffmpeg: libffmpeg.so unavailable for metadata embedding")
                return false
            }
    // Without a readable original there is nothing safe to replace.
    val original = FileIdentity.capture(inFile) ?: return false
    // Keep the real extension on the temp file so ffmpeg can pick the muxer.
    val tmpOut =
        File(
            inFile.parentFile,
            inFile.nameWithoutExtension + ".meta_tmp." + inFile.extension,
        )

    val title = preferences.newTitle.ifEmpty { videoInfo.title }
    val artist = videoInfo.uploader ?: videoInfo.channel ?: ""
    val args =
        mutableListOf(
            ffmpeg.absolutePath,
            "-y",
            "-i",
            inFile.absolutePath,
            "-map",
            "0",
            "-c",
            "copy",
            "-metadata",
            "title=$title",
            "-metadata",
            "artist=$artist",
            "-metadata",
            "album_artist=$artist",
            "-metadata",
            "comment=Sleeve",
            tmpOut.absolutePath,
        )
    return runCatching {
        val proc =
            ProcessBuilder(args)
                .apply {
                    environment()["LD_LIBRARY_PATH"] = libraryPath
                    redirectErrorStream(true)
                }
                .start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        if (code == 0 && tmpOut.exists() && tmpOut.length() > 0) {
            // The copy was made from the file as it was when ffmpeg started; replacing a file that
            // changed since would silently discard that change.
            if (!original.matches(inFile)) {
                logWarn("ffmpeg: ${inFile.name} changed during embedding; kept as is")
                tmpOut.delete()
                false
            } else if (replaceFileSafely(tmpOut, inFile)) {
                logInfo("ffmpeg: metadata embedded into ${inFile.name}")
                true
            } else {
                logWarn("ffmpeg: could not replace original")
                tmpOut.delete()
                false
            }
        } else {
            logWarn("ffmpeg: exit $code ${output.takeLast(300)}")
            tmpOut.delete()
            false
        }
    }.getOrElse {
        logWarn("ffmpeg: embed failed: ${redactUrls(it.message)}")
        tmpOut.delete()
        false
    }
}

/**
 * Replaces [target] with [source] without deleting [target] first: moves
 * [target] to a sibling backup, renames [source] into place, and restores
 * the backup if replacement fails so the original media file is never lost.
 */
internal fun replaceFileSafely(source: File, target: File): Boolean {
    if (!source.isFile || source.length() <= 0L) return false
    if (!target.exists()) {
        return source.renameTo(target)
    }
    val backup = File(target.parentFile, "${target.name}.bak_${System.nanoTime()}")
    if (!target.renameTo(backup)) {
        return false
    }
    if (source.renameTo(target)) {
        backup.delete()
        return true
    }
    backup.renameTo(target)
    return false
}

/** Host only, for logs: a media URL's path and query can carry signed tokens. */
/** Lowercase host of [url] without a trailing dot, or null when it has none. */
internal fun hostOf(url: String?): String? =
    runCatching { URI(url.orEmpty().trim()).host }
        .getOrNull()
        ?.lowercase()
        ?.trimEnd('.')
        ?.takeIf { it.isNotEmpty() }

internal fun hostForLog(url: String): String = hostOf(url) ?: "?"

private val URL_IN_TEXT_REGEX = Regex("""\b(?:https?|wss?)://[^\s"'<>\[\]]+""", RegexOption.IGNORE_CASE)

/**
 * Exception messages and yt-dlp output quote the URL they failed on. Logs keep
 * the host and drop the path and query.
 */
internal fun redactUrls(text: String?): String =
    text.orEmpty().replace(URL_IN_TEXT_REGEX) { match ->
        // Sentence punctuation and a closing bracket around the URL stay in the text.
        var url = match.value
        while (url.isNotEmpty() && (url.last() in ".,:;!?" || (url.last() == ')' && '(' !in url))) {
            url = url.dropLast(1)
        }
        val scheme = url.substringBefore("://")
        val host = url.substringAfter("://").takeWhile { it !in "/?#" }.substringAfterLast('@')
        "$scheme://$host/…" + match.value.substring(url.length)
    }

/** A task id starts with its URL, so logs get a short stable tag instead. */
internal fun taskIdForLog(taskId: String): String = "task-" + taskId.hashCode().toUInt().toString(16)
