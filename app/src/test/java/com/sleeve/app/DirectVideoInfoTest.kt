package com.sleeve.app

import com.sleeve.app.download.engine.DirectMedia
import com.sleeve.app.download.engine.HostResolver
import com.sleeve.app.download.engine.RemoteUrlVerdict
import com.sleeve.app.download.engine.SsrfAwareDns
import com.sleeve.app.download.engine.SsrfConnectResult
import com.sleeve.app.download.engine.evaluateRemoteUrl
import com.sleeve.app.download.engine.isSafeRemoteUrl
import com.sleeve.app.download.engine.openSsrfPinnedHttpUrlConnection
import com.sleeve.app.download.engine.openSsrfPinnedHttpUrlConnectionResult
import com.sleeve.app.download.engine.replaceFileSafely
import com.sleeve.app.download.engine.resolveHttpRedirect
import com.sleeve.app.download.engine.singleFormatHandOffAllowed
import com.sleeve.app.ghostengine.GhostEngine.GalleryItem
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.SleeveQuickDownload
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The direct lane synthesizes VideoInfo without yt-dlp extraction. Its size
 * metadata must come only from the HEAD probe's Content-Length: a known
 * length maps onto fileSizeApprox (so the queue card stops showing a
 * defaulting "0.00 MB"), and an unknown length stays 0 — never invented.
 */
class DirectVideoInfoTest {

    private val url = "https://cdn.example/a/clip.mp4"

    @Test
    fun `known content length maps onto fileSizeApprox`() {
        val info = DownloadUtil.buildDirectVideoInfo(url, "clip", contentLength = 2_516_480L)
        assertNotNull(info)
        assertEquals(2_516_480L, (info!!.fileSizeApprox ?: 0.0).toLong())
        assertEquals("sleeve-direct", info.extractor)
        assertEquals("clip.mp4", info.filename)
        assertEquals("clip", info.title)
    }

    @Test
    fun `unknown content length stays zero and is never invented`() {
        val info = DownloadUtil.buildDirectVideoInfo(url, "clip", contentLength = 0L)
        assertNotNull(info)
        assertEquals(0.0, info!!.fileSizeApprox ?: 0.0, 0.0)
    }

    @Test
    fun `negative server length is treated as unknown`() {
        val info = DownloadUtil.buildDirectVideoInfo(url, "clip", contentLength = -1L)
        assertNotNull(info)
        assertEquals(0.0, info!!.fileSizeApprox ?: 0.0, 0.0)
    }

    @Test
    fun `isSafeRemoteUrl blocks ipv6 loopback private link-local and ipv4-mapped bypasses`() {
        val blocked =
            listOf(
                "http://[::1]:8080/a.mp4",
                "http://[::1]/a.mp4",
                "http://[0:0:0:0:0:0:0:1]/a.mp4",
                "http://[::]/a.mp4",
                "http://[fc00::1]/a.mp4",
                "http://[fd12:3456:789a::1]/a.mp4",
                "http://[fe80::1]/a.mp4",
                "http://[fe80::1%25eth0]/a.mp4",
                "http://[::ffff:127.0.0.1]/a.mp4",
                "http://[::ffff:7f00:1]/a.mp4",
                "http://[::ffff:10.0.0.1]/a.mp4",
                "http://[::ffff:169.254.169.254]/latest/meta-data",
                "http://[::127.0.0.1]/a.mp4",
                "http://[64:ff9b::127.0.0.1]/a.mp4",
                "http://[2002:7f00:0001::1]/a.mp4",
            )
        for (candidate in blocked) {
            assertFalse("Expected IPv6 SSRF URL to be blocked: $candidate", isSafeRemoteUrl(candidate))
        }
    }

    @Test
    fun `isSafeRemoteUrl blocks userinfo localhost private cgnat and numeric ip encodings`() {
        val blocked =
            listOf(
                "http://safe.example@127.0.0.1/a.mp4",
                "http://user:pass@cdn.example/a.mp4",
                "http://127.0.0.1\\@safe.example/a.mp4",
                "http://localhost/a.mp4",
                "http://localhost:8080/a.mp4",
                "http://localhost./a.mp4",
                "http://sub.localhost/a.mp4",
                "http://printer.local/a.mp4",
                "http://metadata.google.internal/computeMetadata/v1/",
                "http://intranet/a.mp4",
                "http://127.0.0.1/a.mp4",
                "http://10.0.0.1/a.mp4",
                "http://172.16.0.1/a.mp4",
                "http://172.31.255.254/a.mp4",
                "http://192.168.1.1/a.mp4",
                "http://169.254.169.254/latest/meta-data",
                "http://0.0.0.0/a.mp4",
                "http://100.64.0.1/a.mp4",
                "http://100.127.255.254/a.mp4",
                "http://2130706433/a.mp4",
                "http://0x7f000001/a.mp4",
                "http://0177.0.0.1/a.mp4",
                "http://127.1/a.mp4",
                "http://127.0.1/a.mp4",
                "http://0/a.mp4",
                "file:///etc/passwd",
                "ftp://cdn.example/a.mp4",
                "javascript:alert(1)",
                "",
                "http://[invalid",
            )
        for (candidate in blocked) {
            assertFalse("Expected unsafe URL to be blocked: $candidate", isSafeRemoteUrl(candidate))
        }
    }

    @Test
    fun `isSafeRemoteUrl allows legitimate public domains via resolver and public ips`() {
        val publicV4 = InetAddress.getByName("93.184.216.34")
        val resolver = HostResolver { arrayOf(publicV4) }
        val allowedHostnames =
            listOf(
                "https://cdn.example/a/clip.mp4",
                "http://example.com:8080/video.mp4",
                "https://cdn.example/a.mp4?sig=foo|bar&x=1",
            )
        for (candidate in allowedHostnames) {
            assertTrue(
                "Expected public URL to be allowed: $candidate",
                isSafeRemoteUrl(candidate, resolver),
            )
        }
        val allowedLiterals =
            listOf(
                "https://1.1.1.1/a.mp4",
                "https://93.184.216.34/a.mp4",
                "https://172.32.0.1/a.mp4",
                "https://100.63.0.1/a.mp4",
                "https://100.128.0.1/a.mp4",
                "https://[2606:4700:4700::1111]/a.mp4",
                "https://[::ffff:8.8.8.8]/a.mp4",
            )
        for (candidate in allowedLiterals) {
            assertTrue("Expected public URL to be allowed: $candidate", isSafeRemoteUrl(candidate))
        }
    }

    @Test
    fun `isSafeRemoteUrl blocks hostnames that resolve to private loopback cgnat or metadata`() {
        val cases =
            listOf(
                "127.0.0.1",
                "10.0.0.5",
                "172.16.9.1",
                "192.168.1.20",
                "169.254.169.254",
                "100.64.0.1",
                "0.0.0.0",
                "::1",
                "fc00::1",
                "fe80::1",
            )
        for (ip in cases) {
            val resolver = HostResolver { arrayOf(InetAddress.getByName(ip)) }
            assertFalse(
                "Expected hostname resolving to $ip to be blocked",
                isSafeRemoteUrl("https://evil.example/a.mp4", resolver),
            )
        }
    }

    @Test
    fun `isSafeRemoteUrl rejects dns rebinding when a later lookup returns a private address`() {
        val publicIp = InetAddress.getByName("1.1.1.1")
        val privateIp = InetAddress.getByName("127.0.0.1")
        val calls = AtomicInteger(0)
        val resolver = HostResolver {
            if (calls.getAndIncrement() == 0) arrayOf(publicIp) else arrayOf(privateIp)
        }
        assertTrue(isSafeRemoteUrl("https://rebinding.example/a.mp4", resolver))
        assertFalse(isSafeRemoteUrl("https://rebinding.example/a.mp4", resolver))
    }

    @Test
    fun `SsrfAwareDns and pinned connection reject private resolutions`() {
        val privateResolver = HostResolver { arrayOf(InetAddress.getByName("192.168.0.2")) }
        try {
            SsrfAwareDns(privateResolver).lookup("cdn.example")
            fail("Expected UnknownHostException for private resolution")
        } catch (_: UnknownHostException) {
            // expected
        }
        assertNull(
            openSsrfPinnedHttpUrlConnection(
                "https://cdn.example/a.mp4",
                resolver = privateResolver,
            )
        )
        val publicResolver = HostResolver { arrayOf(InetAddress.getByName("1.1.1.1")) }
        assertTrue(isSafeRemoteUrl("https://cdn.example/a.mp4", publicResolver))
    }

    @Test
    fun `pinned connection keeps pipe characters that URI would reject`() {
        val publicResolver = HostResolver { arrayOf(InetAddress.getByName("1.1.1.1")) }
        val url = "https://cdn.example/a.mp4?sig=foo|bar&x=1"
        assertTrue(isSafeRemoteUrl(url, publicResolver))
        val opened = openSsrfPinnedHttpUrlConnectionResult(url, publicResolver)
        assertTrue("Expected Opened for URL with '|', got $opened", opened is SsrfConnectResult.Opened)
        (opened as SsrfConnectResult.Opened).connection.disconnect()
    }

    @Test
    fun `redirect resolve keeps pipe characters that URI would reject`() {
        val base = "https://cdn.example/a.mp4?sig=foo|bar"
        val resolved = resolveHttpRedirect(base, "/next?tok=a|b")
        assertNotNull(resolved)
        assertTrue(resolved!!.contains("|"))
        assertTrue(resolved.startsWith("https://cdn.example/next"))
    }

    @Test
    fun `dns failure is unresolved not unsafe`() {
        val failing =
            HostResolver {
                throw UnknownHostException("simulated dns failure")
            }
        assertEquals(
            RemoteUrlVerdict.UNRESOLVED,
            evaluateRemoteUrl("https://cdn.example/a.mp4", failing, resolveDns = true),
        )
        assertFalse(isSafeRemoteUrl("https://cdn.example/a.mp4", failing))
        assertEquals(
            SsrfConnectResult.Unresolved,
            openSsrfPinnedHttpUrlConnectionResult("https://cdn.example/a.mp4", failing),
        )
    }

    @Test
    fun `buildDirectVideoInfo and fetchContentLength never hit network for unsafe urls`() {
        val hits = AtomicInteger(0)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 500
        val listener =
            Thread {
                while (!server.isClosed) {
                    runCatching {
                        server.accept().use { hits.incrementAndGet() }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
        try {
            val localUrl = "http://127.0.0.1:${server.localPort}/secret.mp4"
            assertEquals(DirectMedia.BLOCKED_REDIRECT_LENGTH, DirectMedia.fetchContentLength(localUrl))
            assertNull(DirectMedia.buildDirectVideoInfo(localUrl, "secret"))
            assertNull(DownloadUtil.buildDirectVideoInfo(localUrl, "secret"))
            assertEquals(0, hits.get())
        } finally {
            server.close()
            listener.join(1000)
        }
    }

    @Test
    fun `buildDirectVideoInfo returns null when HEAD redirects to loopback or private target`() {
        val redirectHits = AtomicInteger(0)
        val targetHits = AtomicInteger(0)
        val targetServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        targetServer.soTimeout = 500
        val targetThread =
            Thread {
                while (!targetServer.isClosed) {
                    runCatching {
                        targetServer.accept().use { targetHits.incrementAndGet() }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

        val redirectServer = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        redirectServer.soTimeout = 500
        val redirectLocation = "http://127.0.0.1:${targetServer.localPort}/internal.mp4"
        val redirectThread =
            Thread {
                while (!redirectServer.isClosed) {
                    runCatching {
                        redirectServer.accept().use { socket ->
                            redirectHits.incrementAndGet()
                            val reader = socket.getInputStream().bufferedReader()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val response =
                                "HTTP/1.1 302 Found\r\n" +
                                    "Location: $redirectLocation\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n"
                            socket.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                            socket.getOutputStream().flush()
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

        try {
            val redirectUrl = "http://127.0.0.1:${redirectServer.localPort}/start.mp4"
            assertEquals(
                DirectMedia.BLOCKED_REDIRECT_LENGTH,
                DirectMedia.fetchContentLength(
                    url = redirectUrl,
                    isAllowedInitialUrl = { it == redirectUrl },
                ),
            )
            assertNull(
                DirectMedia.buildDirectVideoInfo(
                    url = redirectUrl,
                    title = "clip",
                    isAllowedInitialUrl = { it == redirectUrl },
                )
            )
            assertTrue("Expected redirect server to be probed", redirectHits.get() >= 2)
            assertEquals("Blocked loopback redirect target must never be contacted", 0, targetHits.get())
            assertNull(
                DownloadUtil.buildDirectVideoInfo(
                    url = url,
                    title = "clip",
                    contentLength = DirectMedia.BLOCKED_REDIRECT_LENGTH,
                )
            )
        } finally {
            redirectServer.close()
            targetServer.close()
            redirectThread.join(1000)
            targetThread.join(1000)
        }
    }

    @Test
    fun `SleeveQuickDownload directPreferences propagates item referer and falls back cleanly on blank`() {
        val withReferer =
            GalleryItem(
                url = "https://i.pximg.net/img-original/img/12345_p0.jpg",
                filename = "12345_p0.jpg",
                referer = "https://www.pixiv.net/artworks/12345",
                category = "pixiv",
            )
        val propagated =
            SleeveQuickDownload.applyDirectPreferences(
                base = DownloadUtil.DownloadPreferences.EMPTY,
                item = withReferer,
            )
        assertTrue(propagated.galleryDirect)
        assertEquals("direct", propagated.formatIdString)
        assertEquals("https://www.pixiv.net/artworks/12345", propagated.referer)
        assertEquals("12345_p0", propagated.newTitle)

        val blankReferer =
            GalleryItem(
                url = "https://cdn.example/photo.jpg",
                filename = "photo.jpg",
                referer = "   ",
                category = "generic",
            )
        val fallback =
            SleeveQuickDownload.applyDirectPreferences(
                base = DownloadUtil.DownloadPreferences.EMPTY.copy(referer = "https://stale.example/"),
                item = blankReferer,
            )
        assertEquals("", fallback.referer)
    }

    @Test
    fun `replaceFileSafely replaces valid files and preserves original on empty or missing source`() {
        val dir = Files.createTempDirectory("sleeve-replace-test").toFile()
        try {
            val target = File(dir, "clip.mp4").apply { writeText("original-bytes") }
            val missing = File(dir, "missing.mp4")
            assertFalse(replaceFileSafely(missing, target))
            assertTrue(target.exists())
            assertEquals("original-bytes", target.readText())

            val empty = File(dir, "empty.mp4").apply { writeBytes(ByteArray(0)) }
            assertFalse(replaceFileSafely(empty, target))
            assertTrue(target.exists())
            assertEquals("original-bytes", target.readText())

            val updated = File(dir, "clip.meta_tmp.mp4").apply { writeText("updated-with-metadata") }
            assertTrue(replaceFileSafely(updated, target))
            assertTrue(target.exists())
            assertEquals("updated-with-metadata", target.readText())
            assertFalse(updated.exists())
            assertEquals(listOf("clip.mp4", "empty.mp4"), dir.list()?.sorted())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `direct synthetic formats are eligible for Ghost handoff and preserve audio vs video routing`() {
        val videoInfo = DownloadUtil.buildDirectVideoInfo("https://cdn.example/clip.mp4", "clip", contentLength = 1024L)!!
        val videoFormat = videoInfo.requestedFormats!!.single()
        assertFalse(videoFormat.isVideoOnly())
        assertFalse(videoFormat.isAudioOnly())
        assertTrue(videoFormat.containsVideo())
        assertTrue(singleFormatHandOffAllowed(videoFormat, mergeToMkv = false))

        val audioInfo = DownloadUtil.buildDirectVideoInfo("https://cdn.example/song.mp3", "song", contentLength = 1024L)!!
        val audioFormat = audioInfo.requestedFormats!!.single()
        assertFalse(audioFormat.isVideoOnly())
        assertTrue(audioFormat.isAudioOnly())
        assertFalse(audioFormat.containsVideo())
        assertTrue(singleFormatHandOffAllowed(audioFormat, mergeToMkv = false))
    }
}
