package com.sleeve.app.download.engine

import com.sleeve.app.util.Format
import com.sleeve.app.util.VideoInfo
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class StreamClassifierTest {

    private lateinit var previousResolver: HostAddressResolver

    @Before
    fun installPublicFakeDns() {
        previousResolver = SsrfDns.resolver
        SsrfDns.resolver = SsrfTestFixtures.publicOnlyResolver
    }

    @After
    fun restoreDns() {
        SsrfDns.resolver = previousResolver
    }

    private data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
    )

    private class MiniHttpServer(
        private val handler: (Request, OutputStream) -> Unit,
    ) : AutoCloseable {
        private val server =
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply {
                soTimeout = 250
            }

        val port: Int get() = server.localPort

        private val thread =
            Thread {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: continue
                    runCatching {
                        socket.use { s ->
                            s.soTimeout = 2_000
                            val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val requestLine = reader.readLine() ?: return@use
                            val parts = requestLine.split(' ')
                            if (parts.size < 2) return@use
                            val headers = LinkedHashMap<String, String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    headers[line.substring(0, colon).trim().lowercase()] =
                                        line.substring(colon + 1).trim()
                                }
                            }
                            val out = s.getOutputStream()
                            handler(Request(parts[0], parts[1], headers), out)
                            out.flush()
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

        override fun close() {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    private fun writeResponse(
        out: OutputStream,
        status: String,
        headers: List<Pair<String, String>> = emptyList(),
        body: ByteArray = ByteArray(0),
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) {
            out.write(body)
        }
    }

    private fun mp4HeaderBytes(): ByteArray =
        byteArrayOf(
            0x00, 0x00, 0x00, 0x20,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
        )

    @Test
    fun `disguised extensionless CDN URLs classify as HLS, DASH, or MP4 over HTTP`() {
        val observedMethod = AtomicReference<String>()
        val observedRange = AtomicReference<String>()
        MiniHttpServer { req, out ->
            when (req.path) {
                "/cdn/stream-hls" -> {
                    observedMethod.set(req.method)
                    observedRange.set(req.headers["range"])
                    val body =
                        "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
                            .toByteArray(Charsets.UTF_8)
                    writeResponse(
                        out,
                        "200 OK",
                        listOf("Content-Type" to "application/octet-stream"),
                        body,
                    )
                }
                "/cdn/stream-dash" -> {
                    val body =
                        "<?xml version=\"1.0\"?><MPD type=\"static\" mediaPresentationDuration=\"PT10M\"></MPD>"
                            .toByteArray(Charsets.UTF_8)
                    writeResponse(
                        out,
                        "200 OK",
                        listOf("Content-Type" to "application/xml"),
                        body,
                    )
                }
                "/cdn/media-blob" -> {
                    val body = mp4HeaderBytes()
                    writeResponse(
                        out,
                        "206 Partial Content",
                        listOf(
                            "Content-Type" to "application/octet-stream",
                            "Content-Range" to "bytes 0-${body.size - 1}/4194304",
                        ),
                        body,
                    )
                }
                else -> writeResponse(out, "404 Not Found")
            }
        }.use { server ->
            val base = "http://127.0.0.1:${server.port}"

            val hls =
                StreamClassifier.classify(
                    url = "$base/cdn/stream-hls",
                    isAllowedInitialUrl = { true },
                    enforceSsrfDnsOnConnect = false
                )
            assertEquals("GET", observedMethod.get())
            assertEquals("bytes=0-1023", observedRange.get())
            assertEquals(StreamKind.HLS_MANIFEST, hls.kind)
            assertFalse(hls.isLive)
            assertFalse(hls.blockedBySsrf)

            val dash =
                StreamClassifier.classify(
                    url = "$base/cdn/stream-dash",
                    isAllowedInitialUrl = { true },
                    enforceSsrfDnsOnConnect = false
                )
            assertEquals(StreamKind.DASH_MANIFEST, dash.kind)
            assertFalse(dash.isLive)

            val mp4 =
                StreamClassifier.classify(
                    url = "$base/cdn/media-blob",
                    isAllowedInitialUrl = { true },
                    enforceSsrfDnsOnConnect = false
                )
            assertEquals(StreamKind.DIRECT_PROGRESSIVE, mp4.kind)
            assertTrue(mp4.acceptRanges)
            assertEquals(4_194_304L, mp4.contentLength)
        }
    }

    @Test
    fun `readAtMost and HTTP probe cap reads at strictly 1024 bytes`() {
        val hugeInput = ByteArray(100_000) { 0x41 }
        val totalReadFromStream = AtomicInteger(0)
        val countingStream =
            object : FilterInputStream(ByteArrayInputStream(hugeInput)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len)
                    if (n > 0) totalReadFromStream.addAndGet(n)
                    return n
                }
            }
        val capped = StreamClassifier.readAtMost(countingStream, 1024)
        assertEquals(1024, capped.size)
        assertEquals(1024, totalReadFromStream.get())

        val shortInput = ByteArray(12) { 0x42 }
        val shortRead = StreamClassifier.readAtMost(ByteArrayInputStream(shortInput), 1024)
        assertEquals(12, shortRead.size)

        // Server ignores Range and responds 200 OK with a 512 KB payload starting with MP4 ftyp.
        val payload = ByteArray(512 * 1024) { 0x00 }
        mp4HeaderBytes().copyInto(payload, destinationOffset = 0)
        MiniHttpServer { _, out ->
            val header =
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: video/mp4\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Content-Length: ${payload.size}\r\n" +
                    "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.US_ASCII))
            var offset = 0
            while (offset < payload.size) {
                val chunk = minOf(1024, payload.size - offset)
                out.write(payload, offset, chunk)
                out.flush()
                offset += chunk
            }
        }.use { server ->
            val url = "http://127.0.0.1:${server.port}/huge-200"
            val result = StreamClassifier.classify(url = url, isAllowedInitialUrl = { true },
                    enforceSsrfDnsOnConnect = false
                )
            assertEquals(StreamKind.DIRECT_PROGRESSIVE, result.kind)
            assertTrue(result.acceptRanges)
            assertEquals(payload.size.toLong(), result.contentLength)
        }
    }

    @Test
    fun `initial unsafe URL fails closed without touching the network`() {
        val hits = AtomicInteger(0)
        MiniHttpServer { _, out ->
            hits.incrementAndGet()
            writeResponse(out, "200 OK")
        }.use { server ->
            val loopback = "http://127.0.0.1:${server.port}/secret"
            val result = StreamClassifier.classify(loopback)
            assertEquals(StreamKind.FALLBACK_YTDLP, result.kind)
            assertTrue(result.blockedBySsrf)
            assertEquals(0, hits.get())

            val metadata = StreamClassifier.classify("http://169.254.169.254/latest/meta-data/")
            assertTrue(metadata.blockedBySsrf)

            val fileScheme = StreamClassifier.classify("file:///etc/passwd")
            assertTrue(fileScheme.blockedBySsrf)
        }
    }

    @Test
    fun `redirects to loopback, cloud metadata, file scheme, or malformed Location fail closed`() {
        val targetHits = AtomicInteger(0)
        MiniHttpServer { _, out ->
            targetHits.incrementAndGet()
            writeResponse(out, "200 OK")
        }.use { targetServer ->
            MiniHttpServer { req, out ->
                when (req.path) {
                    "/to-loopback" ->
                        writeResponse(
                            out,
                            "302 Found",
                            listOf("Location" to "http://127.0.0.1:${targetServer.port}/internal"),
                        )
                    "/to-metadata" ->
                        writeResponse(
                            out,
                            "302 Found",
                            listOf("Location" to "http://169.254.169.254/latest/meta-data/"),
                        )
                    "/to-file" ->
                        writeResponse(
                            out,
                            "302 Found",
                            listOf("Location" to "file:///etc/passwd"),
                        )
                    "/to-malformed" ->
                        writeResponse(
                            out,
                            "302 Found",
                            listOf("Location" to "http://[invalid-host"),
                        )
                    "/to-empty" -> writeResponse(out, "302 Found")
                    else -> writeResponse(out, "404 Not Found")
                }
            }.use { redirectServer ->
                val base = "http://127.0.0.1:${redirectServer.port}"
                for (path in listOf("/to-loopback", "/to-metadata", "/to-file", "/to-malformed", "/to-empty")) {
                    val url = "$base$path"
                    val result =
                        StreamClassifier.classify(
                            url = url,
                            isAllowedInitialUrl = { it == url },
                            enforceSsrfDnsOnConnect = false,
                        )
                    assertEquals("Expected FALLBACK_YTDLP for $path", StreamKind.FALLBACK_YTDLP, result.kind)
                    assertTrue("Expected blockedBySsrf=true for $path", result.blockedBySsrf)
                }
                assertEquals("SSRF target must never be contacted", 0, targetHits.get())
            }
        }
    }

    @Test
    fun `more than 5 redirect hops falls back cleanly while 5 relative hops succeed`() {
        MiniHttpServer { req, out ->
            if (req.path == "/hop-6") {
                val body = "#EXTM3U\n#EXT-X-ENDLIST\n".toByteArray(Charsets.UTF_8)
                writeResponse(
                    out,
                    "200 OK",
                    listOf("Content-Type" to "application/vnd.apple.mpegurl"),
                    body,
                )
            } else {
                val idx = req.path.removePrefix("/hop-").toIntOrNull()
                if (idx != null && idx in 0..5) {
                    writeResponse(out, "302 Found", listOf("Location" to "/hop-${idx + 1}"))
                } else {
                    writeResponse(out, "404 Not Found")
                }
            }
        }.use { server ->
            val base = "http://127.0.0.1:${server.port}"
            val allowLocal: (String) -> Boolean = { it.startsWith("$base/") }

            // hop-0 -> hop-1 -> ... -> hop-6 is 6 redirects (> maxRedirects = 5) -> FALLBACK_YTDLP.
            val tooMany =
                StreamClassifier.classify(
                    url = "$base/hop-0",
                    isAllowedInitialUrl = allowLocal,
                    maxRedirects = 5,
                    isAllowedRedirectUrl = allowLocal,
                    enforceSsrfDnsOnConnect = false
                )
            assertEquals(StreamKind.FALLBACK_YTDLP, tooMany.kind)
            assertFalse(tooMany.blockedBySsrf)

            // hop-1 -> hop-2 -> ... -> hop-6 is 5 redirects (== maxRedirects) -> HLS_MANIFEST.
            val exactlyFive =
                StreamClassifier.classify(
                    url = "$base/hop-1",
                    isAllowedInitialUrl = allowLocal,
                    maxRedirects = 5,
                    isAllowedRedirectUrl = allowLocal,
                    enforceSsrfDnsOnConnect = false
                )
            assertEquals(StreamKind.HLS_MANIFEST, exactlyFive.kind)
            assertEquals("$base/hop-6", exactlyFive.finalUrl)
        }
    }

    @Test
    fun `HTTP 403 and non-2xx responses fall back immediately to yt-dlp`() {
        MiniHttpServer { req, out ->
            when (req.path) {
                "/signed-403" -> writeResponse(out, "403 Forbidden")
                else -> writeResponse(out, "404 Not Found")
            }
        }.use { server ->
            val base = "http://127.0.0.1:${server.port}"
            val forbidden =
                StreamClassifier.classify(
                    url = "$base/signed-403",
                    isAllowedInitialUrl = { true },
                    enforceSsrfDnsOnConnect = false
                )
            assertEquals(StreamKind.FALLBACK_YTDLP, forbidden.kind)
            assertFalse(forbidden.blockedBySsrf)

            val notFound =
                StreamClassifier.classify(
                    url = "$base/missing-404",
                    isAllowedInitialUrl = { true },
                    enforceSsrfDnsOnConnect = false
                )
            assertEquals(StreamKind.FALLBACK_YTDLP, notFound.kind)
            assertFalse(notFound.blockedBySsrf)
        }

        val pure403 =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/signed",
                statusCode = 403,
                contentType = "video/mp4",
                acceptRangesHeader = "bytes",
                contentRangeHeader = null,
                contentLengthHeader = 1024L,
                bodyPrefixBytes = mp4HeaderBytes(),
            )
        assertEquals(StreamKind.FALLBACK_YTDLP, pure403.kind)
    }

    @Test
    fun `DRM streams fail fast while standard AES-128 and NONE HLS are allowed`() {
        val sampleAes =
            "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\"\n#EXTINF:4.0,\nseg0.ts\n"
        val sampleAesResult =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/drm1",
                statusCode = 200,
                contentType = "application/vnd.apple.mpegurl",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = sampleAes.length.toLong(),
                bodyPrefixBytes = sampleAes.toByteArray(),
            )
        assertEquals(StreamKind.DRM_PROTECTED, sampleAesResult.kind)
        assertEquals(DRM_UNSUPPORTED_MESSAGE, sampleAesResult.drmMessage)

        val widevineKeyFormat =
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\",URI=\"data:text/plain;base64,AAA\"\n"
        val widevineResult =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/drm2",
                statusCode = 200,
                contentType = "application/x-mpegurl",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = widevineKeyFormat.length.toLong(),
                bodyPrefixBytes = widevineKeyFormat.toByteArray(),
            )
        assertEquals(StreamKind.DRM_PROTECTED, widevineResult.kind)
        assertEquals(DRM_UNSUPPORTED_MESSAGE, widevineResult.drmMessage)

        val fairPlay =
            "#EXTM3U\n#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES-CTR,KEYFORMAT=\"com.apple.streamingkeydelivery\"\n"
        assertEquals(
            StreamKind.DRM_PROTECTED,
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/drm3",
                statusCode = 200,
                contentType = "text/plain",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = fairPlay.length.toLong(),
                bodyPrefixBytes = fairPlay.toByteArray(),
            ).kind,
        )

        val dashDrm =
            """<?xml version="1.0"?><MPD type="static"><Period><AdaptationSet><ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011"/></AdaptationSet></Period></MPD>"""
        val dashDrmResult =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/drm4",
                statusCode = 200,
                contentType = "application/dash+xml",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = dashDrm.length.toLong(),
                bodyPrefixBytes = dashDrm.toByteArray(),
            )
        assertEquals(StreamKind.DRM_PROTECTED, dashDrmResult.kind)
        assertEquals(DRM_UNSUPPORTED_MESSAGE, dashDrmResult.drmMessage)

        // Standard AES-128 and NONE HLS are supported by N_m3u8DL-RE and must NOT be flagged as DRM.
        val aes128 =
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.example/key.bin\"\n#EXTINF:6.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
        val aes128Result =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/ok-aes",
                statusCode = 200,
                contentType = "application/vnd.apple.mpegurl",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = aes128.length.toLong(),
                bodyPrefixBytes = aes128.toByteArray(),
            )
        assertEquals(StreamKind.HLS_MANIFEST, aes128Result.kind)
        assertNull(aes128Result.drmMessage)

        val methodNone = "#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:6.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
        val noneResult =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/ok-none",
                statusCode = 200,
                contentType = "application/vnd.apple.mpegurl",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = methodNone.length.toLong(),
                bodyPrefixBytes = methodNone.toByteArray(),
            )
        assertEquals(StreamKind.HLS_MANIFEST, noneResult.kind)
    }

    @Test
    fun `live vs VOD detection handles HLS and DASH manifests including UTF-8 BOM`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val hlsLiveBytes = bom + "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nchunk1.ts\n".toByteArray()
        val hlsLive =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/live",
                statusCode = 200,
                contentType = "text/plain",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = hlsLiveBytes.size.toLong(),
                bodyPrefixBytes = hlsLiveBytes,
            )
        assertEquals(StreamKind.HLS_MANIFEST, hlsLive.kind)
        assertTrue(hlsLive.isLive)

        val hlsVodType =
            "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nchunk1.ts\n"
        val hlsVodByHeader =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/vod-long",
                statusCode = 200,
                contentType = "application/vnd.apple.mpegurl",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = hlsVodType.length.toLong(),
                bodyPrefixBytes = hlsVodType.toByteArray(),
            )
        assertEquals(StreamKind.HLS_MANIFEST, hlsVodByHeader.kind)
        assertFalse(hlsVodByHeader.isLive)

        val hlsMaster =
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\n720p.m3u8\n"
        val hlsMasterResult =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/master",
                statusCode = 200,
                contentType = "application/vnd.apple.mpegurl",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = hlsMaster.length.toLong(),
                bodyPrefixBytes = hlsMaster.toByteArray(),
            )
        assertEquals(StreamKind.HLS_MANIFEST, hlsMasterResult.kind)
        assertFalse(hlsMasterResult.isLive)

        val dashLive = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"></MPD>"""
        val dashLiveResult =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/dash-live",
                statusCode = 200,
                contentType = "application/dash+xml",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = dashLive.length.toLong(),
                bodyPrefixBytes = dashLive.toByteArray(),
            )
        assertEquals(StreamKind.DASH_MANIFEST, dashLiveResult.kind)
        assertTrue(dashLiveResult.isLive)

        val dashVod = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static"></MPD>"""
        val dashVodResult =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/dash-vod",
                statusCode = 200,
                contentType = "application/dash+xml",
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentLengthHeader = dashVod.length.toLong(),
                bodyPrefixBytes = dashVod.toByteArray(),
            )
        assertEquals(StreamKind.DASH_MANIFEST, dashVodResult.kind)
        assertFalse(dashVodResult.isLive)
    }

    @Test
    fun `binary magic detects progressive media while HTML, JSON, and plain text fall back`() {
        val magicSamples =
            listOf(
                mp4HeaderBytes(),
                byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01), // EBML
                "ID3\u0003\u0000".toByteArray(),
                "OggS\u0000".toByteArray(),
                "fLaC\u0000".toByteArray(),
                "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(),
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()), // JPEG
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A), // PNG
                "GIF89a".toByteArray(),
            )
        for (sample in magicSamples) {
            val res =
                StreamClassifier.classifyResponse(
                    finalUrl = "https://cdn.example/blob",
                    statusCode = 206,
                    contentType = "",
                    acceptRangesHeader = null,
                    contentRangeHeader = "bytes 0-1023/9999",
                    contentLengthHeader = 1024L,
                    bodyPrefixBytes = sample,
                )
            assertEquals(StreamKind.DIRECT_PROGRESSIVE, res.kind)
            assertTrue(res.acceptRanges)
            assertEquals(9999L, res.contentLength)
        }

        for (mime in listOf("text/html; charset=utf-8", "application/json", "text/plain")) {
            val res =
                StreamClassifier.classifyResponse(
                    finalUrl = "https://example.com/page",
                    statusCode = 200,
                    contentType = mime,
                    acceptRangesHeader = "bytes",
                    contentRangeHeader = null,
                    contentLengthHeader = 2048L,
                    bodyPrefixBytes = "<html><body>hello</body></html>".toByteArray(),
                )
            assertEquals("Expected FALLBACK_YTDLP for $mime", StreamKind.FALLBACK_YTDLP, res.kind)
        }
    }

    @Test
    fun `stripSensitiveHeaders removes Cookie, Authorization, and Proxy-Authorization case-insensitively`() {
        val raw =
            mapOf(
                "Cookie" to "session=secret",
                "authorization" to "Bearer tok123",
                "PROXY-AUTHORIZATION" to "Basic abc",
                "Referer" to "https://example.com/",
                "User-Agent" to "Mozilla/5.0",
            )
        val stripped = StreamClassifier.stripSensitiveHeaders(raw)
        assertEquals(
            mapOf(
                "Referer" to "https://example.com/",
                "User-Agent" to "Mozilla/5.0",
            ),
            stripped,
        )
    }

    @Test
    fun `routeForClassification maps every stream kind to the expected engine`() {
        assertEquals(
            PreferredEngine.REJECT_DRM,
            routeForClassification(
                StreamClassification(StreamKind.DRM_PROTECTED, "https://cdn.example/a", drmMessage = DRM_UNSUPPORTED_MESSAGE),
            ),
        )
        assertEquals(
            PreferredEngine.NM3U8,
            routeForClassification(StreamClassification(StreamKind.HLS_MANIFEST, "https://cdn.example/a")),
        )
        assertEquals(
            PreferredEngine.NM3U8,
            routeForClassification(StreamClassification(StreamKind.DASH_MANIFEST, "https://cdn.example/a")),
        )
        assertEquals(
            PreferredEngine.GHOST,
            routeForClassification(
                StreamClassification(StreamKind.DIRECT_PROGRESSIVE, "https://cdn.example/a", acceptRanges = true),
            ),
        )
        assertEquals(
            PreferredEngine.YTDLP,
            routeForClassification(
                StreamClassification(StreamKind.DIRECT_PROGRESSIVE, "https://cdn.example/a", acceptRanges = false),
            ),
        )
        assertEquals(
            PreferredEngine.YTDLP,
            routeForClassification(StreamClassification(StreamKind.FALLBACK_YTDLP, "https://cdn.example/a")),
        )
    }

    @Test
    fun `DirectMedia buildVideoInfoFromClassification synthesizes manifest and progressive VideoInfo cleanly`() {
        assertEquals(
            DirectMedia.DirectInfoResult.Blocked,
            DirectMedia.buildVideoInfoFromClassification(
                StreamClassification(StreamKind.FALLBACK_YTDLP, "https://cdn.example/a", blockedBySsrf = true),
                title = "blocked",
            ),
        )

        try {
            DirectMedia.buildVideoInfoFromClassification(
                StreamClassification(
                    StreamKind.DRM_PROTECTED,
                    "https://cdn.example/drm",
                    drmMessage = DRM_UNSUPPORTED_MESSAGE,
                ),
                title = "drm",
            )
            fail("Expected DrmProtectedStreamException")
        } catch (ex: DrmProtectedStreamException) {
            assertEquals(DRM_UNSUPPORTED_MESSAGE, ex.message)
        }

        val hlsInfo =
            DirectMedia.buildVideoInfoFromClassification(
                StreamClassification(
                    kind = StreamKind.HLS_MANIFEST,
                    finalUrl = "https://cdn.example/live/abc",
                    isLive = true,
                ),
                title = "Live Feed",
            )
            .readyInfo()
        assertNotNull(hlsInfo)
        assertEquals("m3u8", hlsInfo!!.ext)
        assertEquals("is_live", hlsInfo.liveStatus)
        val hlsFormat = hlsInfo.requestedFormats!!.single()
        assertEquals("manifest", hlsFormat.formatId)
        assertEquals("m3u8", hlsFormat.ext)
        assertEquals("https://cdn.example/live/abc", hlsFormat.url)
        assertEquals("h264", hlsFormat.vcodec)
        assertEquals("aac", hlsFormat.acodec)
        assertTrue(singleFormatHandOffAllowed(hlsFormat, mergeToMkv = false))

        val dashInfo =
            DirectMedia.buildVideoInfoFromClassification(
                StreamClassification(
                    kind = StreamKind.DASH_MANIFEST,
                    finalUrl = "https://cdn.example/vod/stream",
                    isLive = false,
                ),
                title = "",
            )
            .readyInfo()
        assertNotNull(dashInfo)
        assertEquals("mpd", dashInfo!!.ext)
        assertNull(dashInfo.liveStatus)
        assertEquals("manifest", dashInfo.requestedFormats!!.single().formatId)

        val directInfo =
            DirectMedia.buildVideoInfoFromClassification(
                StreamClassification(
                    kind = StreamKind.DIRECT_PROGRESSIVE,
                    finalUrl = "https://cdn.example/blob/12345",
                    contentType = "video/mp4",
                    contentLength = 8_388_608L,
                    acceptRanges = true,
                ),
                title = "Clip",
            )
            .readyInfo()
        assertNotNull(directInfo)
        assertEquals("mp4", directInfo!!.ext)
        assertEquals("Clip.mp4", directInfo.filename)
        assertEquals(8_388_608L, (directInfo.fileSizeApprox ?: 0.0).toLong())

        assertNull(
            DirectMedia.buildVideoInfoFromClassification(
                StreamClassification(StreamKind.FALLBACK_YTDLP, "https://example.com/page"),
                title = "page",
            ),
        )
    }

    @Test
    fun `shouldPreflightUrl skips known page extractors and allows unknown CDN or manifest URLs`() {
        val skipped =
            listOf(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "https://youtu.be/dQw4w9WgXcQ",
                "https://open.spotify.com/track/123",
                "https://www.audible.com/pd/Book/B001",
                "https://www.audible.co.uk/pd/Book/B001",
                "https://www.instagram.com/reel/abc/",
                "https://www.tiktok.com/@user/video/123",
                "https://twitter.com/user/status/123",
                "https://x.com/user/status/123",
                "https://www.reddit.com/r/videos/comments/abc/title/",
            )
        for (url in skipped) {
            assertFalse("Expected known extractor URL to skip preflight: $url", StreamClassifier.shouldPreflightUrl(url))
        }

        val preflighted =
            listOf(
                "https://cdn.example.com/stream/abc123",
                "https://edge.example.net/live/index.m3u8",
                "https://media.example.org/dash/manifest.mpd",
                "https://video.twimg.com/ext_tw_video/123/pl.m3u8",
                "http://127.0.0.1/internal",
            )
        for (url in preflighted) {
            assertTrue("Expected CDN/unknown URL to be preflighted: $url", StreamClassifier.shouldPreflightUrl(url))
        }
    }

    @Test
    fun `shouldRouteThroughGuard routes known hosts playlists cookies and search urls`() {
        val routed =
            listOf(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "https://youtu.be/dQw4w9WgXcQ",
                "https://www.youtube.com/playlist?list=PL123",
                "https://www.instagram.com/reel/abc/",
                "https://www.audible.com/pd/Book/B001",
                "https://cdn.example.com/stream/abc123",
                "ytsearch10:lofi beats",
                "ytmsearch5:lofi beats",
                "ytsearch:lofi beats",
            )
        for (url in routed) {
            assertTrue("Expected guard routing: $url", StreamClassifier.shouldRouteThroughGuard(url))
        }
        val unrouted = listOf("", "   ", "ftp://example.com/file", "magnet:?xt=urn:btih:abc")
        for (url in unrouted) {
            assertFalse("Expected no guard routing: $url", StreamClassifier.shouldRouteThroughGuard(url))
        }
        // Rollback flag off restores known-host routing, nothing else.
        assertFalse(
            StreamClassifier.shouldRouteThroughGuard(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                guardKnownExtractorHosts = false,
            ),
        )
        assertFalse(
            StreamClassifier.shouldRouteThroughGuard(
                "ytsearch10:lofi beats",
                guardKnownExtractorHosts = false,
            ),
        )
        assertTrue(
            StreamClassifier.shouldRouteThroughGuard(
                "https://cdn.example.com/stream/abc123",
                guardKnownExtractorHosts = false,
            ),
        )
    }

    @Test
    fun `unparseable http urls fail closed and never skip the guard`() {
        // Signed URLs with a raw pipe, spaces or unescaped query characters
        // make java.net.URI throw; routing must not return false for them.
        val malformed =
            listOf(
                "https://cdn.example.com/video?sig=a|b",
                "https://cdn.example.com/video?sig=a b",
                "HTTPS://cdn.example.com/video?sig=a|b",
                "  https://cdn.example.com/video?sig=a|b  ",
            )
        for (url in malformed) {
            assertTrue("Expected guard routing: $url", StreamClassifier.shouldRouteThroughGuard(url))
            assertTrue(
                "Expected guard routing with rollback flag off: $url",
                StreamClassifier.shouldRouteThroughGuard(url, guardKnownExtractorHosts = false),
            )
        }
        // A malformed authority cannot parse to a validated host: blocked.
        assertEquals(
            RemoteUrlVerdict.UNSAFE,
            evaluateRemoteUrl("https://exa mple.com/video"),
        )
        assertEquals(
            RemoteUrlVerdict.UNSAFE,
            evaluateRemoteUrl("https://user@127.0.0.1/video"),
        )
    }

    @Test
    fun `audible allowlist matches exact domains only`() {
        val known =
            listOf(
                "https://www.audible.com/pd/Book/B001",
                "https://api.audible.co.uk/1.0/catalog/products/B001",
                "https://audible.de/pd/Book/B001",
                "https://www.audible.com.au/pd/Book/B001",
            )
        for (url in known) {
            assertFalse("Expected known extractor: $url", StreamClassifier.shouldPreflightUrl(url))
        }
        val attacker =
            listOf(
                "https://audible.attacker.example/pd/Book/B001",
                "https://evil.audible.com.attacker.org/pd/Book/B001",
                "https://notaudible.com/pd/Book/B001",
            )
        for (url in attacker) {
            assertTrue("Expected preflight for attacker host: $url", StreamClassifier.shouldPreflightUrl(url))
            assertTrue("Expected guard routing: $url", StreamClassifier.shouldRouteThroughGuard(url))
        }
    }

    @Test
    fun `GhostHttpTransferEngine isManifestCandidate rejects extensionless manifests and SleeveManifest`() {
        val hlsExtensionless =
            Format(
                formatId = "manifest",
                ext = "m3u8",
                url = "https://cdn.example.com/stream/abc123",
                vcodec = "h264",
                acodec = "aac",
            )
        val dashExtensionless =
            Format(
                formatId = "manifest",
                ext = "mpd",
                url = "https://cdn.example.com/stream/abc123",
                vcodec = "h264",
                acodec = "aac",
            )
        val sleeveManifestOnly =
            Format(
                formatId = "manifest",
                ext = "bin",
                url = "https://cdn.example.com/stream/abc123",
                vcodec = "h264",
                acodec = "aac",
            )
        val urlHintManifest =
            Format(
                formatId = "0",
                ext = "mp4",
                url = "https://cdn.example.com/live/master.m3u8?tok=1",
                vcodec = "h264",
                acodec = "aac",
            )
        val progressiveMp4 =
            Format(
                formatId = "direct",
                ext = "mp4",
                url = "https://cdn.example.com/stream/abc123",
                vcodec = "h264",
                acodec = "aac",
            )

        assertTrue(GhostHttpTransferEngine.isManifestCandidate(hlsExtensionless))
        assertTrue(GhostHttpTransferEngine.isManifestCandidate(dashExtensionless))
        assertTrue(GhostHttpTransferEngine.isManifestCandidate(sleeveManifestOnly, extractorKey = "SleeveManifest"))
        assertTrue(GhostHttpTransferEngine.isManifestCandidate(urlHintManifest))
        assertFalse(GhostHttpTransferEngine.isManifestCandidate(progressiveMp4, extractorKey = "SleeveDirect"))
    }

    @Test
    fun `DirectMedia buildVideoInfoFromClassification fails closed on unsafe loopback URL`() {
        assertEquals(
            DirectMedia.DirectInfoResult.Blocked,
            DirectMedia.buildVideoInfoFromClassification(
                StreamClassification(
                    kind = StreamKind.DIRECT_PROGRESSIVE,
                    finalUrl = "http://127.0.0.1/secret.mp4",
                    contentType = "video/mp4",
                    contentLength = 1024L,
                    acceptRanges = true,
                    blockedBySsrf = false,
                ),
                title = "secret",
            ),
        )
        assertEquals(
            DirectMedia.DirectInfoResult.Blocked,
            DirectMedia.buildVideoInfoFromClassification(
                StreamClassification(
                    kind = StreamKind.HLS_MANIFEST,
                    finalUrl = "http://127.0.0.1/live/index",
                    blockedBySsrf = false,
                ),
                title = "secret-live",
            ),
        )
    }

    @Test
    fun `application octet-stream requires media magic bytes to classify as DIRECT_PROGRESSIVE`() {
        val nonMediaOctet =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/download/archive",
                statusCode = 200,
                contentType = "application/octet-stream",
                acceptRangesHeader = "bytes",
                contentRangeHeader = null,
                contentLengthHeader = 4096L,
                bodyPrefixBytes = "PK\u0003\u0004not-a-media-file".toByteArray(),
            )
        assertEquals(StreamKind.FALLBACK_YTDLP, nonMediaOctet.kind)

        val emptyOctet =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/download/empty",
                statusCode = 200,
                contentType = "application/octet-stream",
                acceptRangesHeader = "bytes",
                contentRangeHeader = null,
                contentLengthHeader = 0L,
                bodyPrefixBytes = ByteArray(0),
            )
        assertEquals(StreamKind.FALLBACK_YTDLP, emptyOctet.kind)

        val mp4Octet =
            StreamClassifier.classifyResponse(
                finalUrl = "https://cdn.example/download/blob",
                statusCode = 206,
                contentType = "application/octet-stream",
                acceptRangesHeader = null,
                contentRangeHeader = "bytes 0-1023/2048",
                contentLengthHeader = 1024L,
                bodyPrefixBytes = mp4HeaderBytes(),
            )
        assertEquals(StreamKind.DIRECT_PROGRESSIVE, mp4Octet.kind)
        assertTrue(mp4Octet.acceptRanges)
        assertEquals(2048L, mp4Octet.contentLength)
    }

    @Test
    fun `slow server exceeding read timeout falls back to ytdlp without ssrf block`() {
        val serverSocket = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val serverThread =
            Thread {
                    runCatching {
                        serverSocket.accept().use { client ->
                            Thread.sleep(500L)
                            client.close()
                        }
                    }
                }
                .apply {
                    isDaemon = true
                    start()
                }
        try {
            val url = "http://127.0.0.1:${serverSocket.localPort}/slow-archive-video.mp4"
            val result =
                StreamClassifier.classify(
                    url = url,
                    isAllowedInitialUrl = { true },
                    connectTimeoutMs = 200,
                    readTimeoutMs = 150,
                    enforceSsrfDnsOnConnect = false
                )
            assertEquals(StreamKind.FALLBACK_YTDLP, result.kind)
            assertFalse(result.blockedBySsrf)
            assertEquals(PreferredEngine.YTDLP, routeForClassification(result))
        } finally {
            runCatching { serverSocket.close() }
            serverThread.join(1_000L)
        }
    }

    @Test
    fun `probe sends the UA but never session headers, injected lines, or an https Referer to http`() {
        val seen = java.util.concurrent.atomic.AtomicReference<Map<String, String>>()
        MiniHttpServer { req, out ->
            seen.set(req.headers)
            val body = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720\nv/720.m3u8\n".toByteArray()
            writeResponse(out, "200 OK", listOf("Content-Type" to "application/vnd.apple.mpegurl"), body)
        }.use { server ->
            val url = "http://127.0.0.1:${server.port}/api/hls/stream"
            val result =
                StreamClassifier.classify(
                    url = url,
                    isAllowedInitialUrl = { it == url },
                    enforceSsrfDnsOnConnect = false,
                    requestHeaders =
                        mapOf(
                            "Referer" to "https://movies.example/watch/9\r\nX-Evil: 1",
                            "User-Agent" to "PageUA/1",
                            "Cookie" to "sid=secret",
                            "Authorization" to "Bearer secret",
                        ),
                    maxBodyBytes = MAX_MANIFEST_PROBE_BYTES,
                )
            assertEquals(StreamKind.HLS_MANIFEST, result.kind)
            assertTrue(result.manifestText.contains("RESOLUTION=1280x720"))
            val headers = seen.get()
            // https page to an http target: strict-origin sends no Referer,
            // and the injected line never becomes a header of its own.
            assertEquals(null, headers["referer"])
            assertEquals("PageUA/1", headers["user-agent"])
            assertEquals(null, headers["cookie"])
            assertEquals(null, headers["authorization"])
            assertEquals(null, headers["x-evil"])
            assertEquals("bytes=0-${MAX_MANIFEST_PROBE_BYTES - 1}", headers["range"])
        }
    }

    @Test
    fun `a header value OkHttp would refuse is dropped instead of failing the probe`() {
        val seen = java.util.concurrent.atomic.AtomicReference<Map<String, String>>()
        MiniHttpServer { req, out ->
            seen.set(req.headers)
            writeResponse(out, "200 OK", listOf("Content-Type" to "application/vnd.apple.mpegurl"), "#EXTM3U\n".toByteArray())
        }.use { server ->
            val url = "http://127.0.0.1:${server.port}/live.m3u8"
            val result =
                StreamClassifier.classify(
                    url = url,
                    isAllowedInitialUrl = { true },
                    enforceSsrfDnsOnConnect = false,
                    requestHeaders = mapOf("Referer" to "https://filme.example/pagină", "User-Agent" to "UA/1"),
                )
            assertEquals(StreamKind.HLS_MANIFEST, result.kind)
            assertEquals(null, seen.get()["referer"])
            assertEquals("UA/1", seen.get()["user-agent"])
        }
    }

    @Test
    fun `a DRM key past the first 1 KB is caught by the 64 KB manifest read`() {
        val body =
            buildString {
                    append("#EXTM3U\n#EXT-X-TARGETDURATION:4\n")
                    repeat(200) { append("#EXTINF:4.0,\nseg$it.ts\n") }
                    append("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\"\n")
                    repeat(10) { append("#EXTINF:4.0,\nenc$it.ts\n") }
                    append("#EXT-X-ENDLIST\n")
                }
                .toByteArray()
        assertTrue(body.size > StreamClassifier.MAX_PROBE_BYTES)
        MiniHttpServer { _, out ->
            writeResponse(out, "200 OK", listOf("Content-Type" to "application/vnd.apple.mpegurl"), body)
        }.use { server ->
            val url = "http://127.0.0.1:${server.port}/media.m3u8"
            val small = StreamClassifier.classify(url = url, isAllowedInitialUrl = { true }, enforceSsrfDnsOnConnect = false)
            assertEquals(StreamKind.HLS_MANIFEST, small.kind)
            val full =
                StreamClassifier.classify(
                    url = url,
                    isAllowedInitialUrl = { true },
                    enforceSsrfDnsOnConnect = false,
                    maxBodyBytes = MAX_MANIFEST_PROBE_BYTES,
                )
            assertEquals(StreamKind.DRM_PROTECTED, full.kind)
            assertEquals(true, manifestFactsFrom(full)?.drm)
        }
    }

    @Test
    fun `probe referer is stripped of query and dropped on a cross origin redirect`() {
        val seenReferers = mutableListOf<String?>()
        MiniHttpServer { req, out ->
            seenReferers += req.headers["referer"]
            writeResponse(
                out,
                "200 OK",
                listOf("Content-Type" to "application/vnd.apple.mpegurl"),
                "#EXTM3U\n".toByteArray(),
            )
        }.use { target ->
            MiniHttpServer { req, out ->
                seenReferers += req.headers["referer"]
                when (req.path) {
                    "/same" -> writeResponse(out, "302 Found", listOf("Location" to "/final"))
                    "/final" ->
                        writeResponse(
                            out,
                            "200 OK",
                            listOf("Content-Type" to "application/vnd.apple.mpegurl"),
                            "#EXTM3U\n".toByteArray(),
                        )
                    else ->
                        writeResponse(
                            out,
                            "302 Found",
                            listOf("Location" to "http://127.0.0.1:${target.port}/m.m3u8"),
                        )
                }
            }.use { origin ->
                val page = "http://127.0.0.1:${origin.port}/watch/9?token=secret#t=3"
                val sameOrigin =
                    StreamClassifier.classify(
                        url = "http://127.0.0.1:${origin.port}/same",
                        isAllowedInitialUrl = { true },
                        isAllowedRedirectUrl = { true },
                        enforceSsrfDnsOnConnect = false,
                        requestHeaders = mapOf("Referer" to page),
                        maxBodyBytes = MAX_MANIFEST_PROBE_BYTES,
                    )
                assertEquals(StreamKind.HLS_MANIFEST, sameOrigin.kind)

                val crossOrigin =
                    StreamClassifier.classify(
                        url = "http://127.0.0.1:${origin.port}/away",
                        isAllowedInitialUrl = { true },
                        isAllowedRedirectUrl = { true },
                        enforceSsrfDnsOnConnect = false,
                        requestHeaders = mapOf("Referer" to page),
                        maxBodyBytes = MAX_MANIFEST_PROBE_BYTES,
                    )
                assertEquals(StreamKind.HLS_MANIFEST, crossOrigin.kind)
            }
        }
        val stripped = seenReferers.first()
        assertTrue(stripped != null && stripped.endsWith("/watch/9"))
        assertEquals(listOf(stripped, stripped, stripped, null), seenReferers)
    }

    @Test
    fun `probe headers do not let a redirect reach a private address`() {
        val targetHits = AtomicInteger(0)
        MiniHttpServer { _, out ->
            targetHits.incrementAndGet()
            writeResponse(out, "200 OK", body = "#EXTM3U\n".toByteArray())
        }.use { target ->
            MiniHttpServer { _, out ->
                writeResponse(out, "302 Found", listOf("Location" to "http://127.0.0.1:${target.port}/m.m3u8"))
            }.use { redirect ->
                val url = "http://127.0.0.1:${redirect.port}/api/hls/stream"
                val result =
                    StreamClassifier.classify(
                        url = url,
                        isAllowedInitialUrl = { it == url },
                        enforceSsrfDnsOnConnect = false,
                        requestHeaders = mapOf("Referer" to "https://movies.example/watch/9"),
                        maxBodyBytes = MAX_MANIFEST_PROBE_BYTES,
                    )
                assertTrue(result.blockedBySsrf)
                assertEquals(null, manifestFactsFrom(result))
                assertEquals(0, targetHits.get())
            }
        }
    }
}

private fun DirectMedia.DirectInfoResult?.readyInfo(): VideoInfo? =
    (this as? DirectMedia.DirectInfoResult.Ready)?.info
