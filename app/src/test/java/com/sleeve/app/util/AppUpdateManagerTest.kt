package com.sleeve.app.util

import com.sleeve.app.BuildConfig
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateManagerTest {

    private val arm64 = "Sleeve-arm64-release.apk" to "sha256:" + "aa".repeat(32)
    private val x86_64 = "Sleeve-x86_64-release.apk" to "sha256:" + "bb".repeat(32)
    private val generic = "Sleeve-generic-release.apk" to "sha256:" + "cc".repeat(32)

    private fun release(vararg assets: Pair<String, String>): JsonObject =
        Json.parseToJsonElement(
                """
                {"assets":[
                  ${assets.joinToString(",") { (name, digest) ->
                      """{"name":"$name","browser_download_url":"https://example.invalid/$name","digest":"$digest"}"""
                  }}
                ]}
                """
            )
            .jsonObject

    private fun JsonObject.assetName(): String? = this["name"]?.jsonPrimitive?.content

    private fun JsonObject.assetDigest(): String? = this["digest"]?.jsonPrimitive?.content

    @Test
    fun arm64DeviceSelectsTheArm64AssetAndItsDigest() {
        val asset =
            AppUpdateManager.releaseAsset(
                release(generic, x86_64, arm64),
                listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
            )

        assertEquals(arm64.first, asset?.assetName())
        assertEquals(arm64.second, asset?.assetDigest())
    }

    @Test
    fun x86_64DeviceSelectsTheX86_64AssetAndItsDigest() {
        val asset =
            AppUpdateManager.releaseAsset(
                release(generic, x86_64, arm64),
                listOf("x86_64", "x86"),
            )

        assertEquals(x86_64.first, asset?.assetName())
        assertEquals(x86_64.second, asset?.assetDigest())
    }

    @Test
    fun theFirstSupportedAbiWins() {
        val asset =
            AppUpdateManager.releaseAsset(release(arm64, x86_64), listOf("x86_64", "arm64-v8a"))

        assertEquals(x86_64.first, asset?.assetName())
    }

    @Test
    fun unknownAbiFallsBackToTheUniversalAsset() {
        val asset =
            AppUpdateManager.releaseAsset(
                release(arm64, generic),
                listOf("armeabi-v7a", "armeabi"),
            )

        assertEquals(generic.first, asset?.assetName())
        assertEquals(generic.second, asset?.assetDigest())
    }

    @Test
    fun missingPreferredAssetFallsBackToTheUniversalAsset() {
        val asset = AppUpdateManager.releaseAsset(release(generic), listOf("arm64-v8a"))

        assertEquals(generic.first, asset?.assetName())
        assertEquals(generic.second, asset?.assetDigest())
    }

    @Test
    fun releaseWithoutAUsableAssetIsSkipped() {
        assertNull(AppUpdateManager.releaseAsset(release(arm64), listOf("armeabi-v7a")))
    }

    @Test
    fun theStableChannelRefusesPrereleases() {
        // A beta tag must never be offered to someone who asked for stable.
        assertFalse(AppUpdateManager.channelAccepts(prerelease = true, channel = STABLE))
        assertTrue(AppUpdateManager.channelAccepts(prerelease = true, channel = PRE_RELEASE))
    }

    @Test
    fun theStableChannelAcceptsFullReleases() {
        assertTrue(AppUpdateManager.channelAccepts(prerelease = false, channel = STABLE))
    }

    @Test
    fun thePrereleaseChannelTakesBothKinds() {
        assertTrue(AppUpdateManager.channelAccepts(prerelease = false, channel = PRE_RELEASE))
        assertTrue(AppUpdateManager.channelAccepts(prerelease = true, channel = PRE_RELEASE))
    }

    @Test
    fun inAppUpdaterBuildConfigFlagMatchesProductFlavor() {
        if (BuildConfig.FLAVOR == "fdroid") {
            assertFalse(BuildConfig.ENABLE_IN_APP_UPDATER)
        } else {
            assertTrue(BuildConfig.ENABLE_IN_APP_UPDATER)
        }
    }

    @Test
    fun sanitizeReleaseTagAcceptsValidSemverTags() {
        assertEquals("2.1.2", AppUpdateManager.sanitizeReleaseTag("v2.1.2"))
        assertEquals("2.1.2", AppUpdateManager.sanitizeReleaseTag("V2.1.2"))
        assertEquals("2.1.2", AppUpdateManager.sanitizeReleaseTag("2.1.2"))
        assertEquals("2.2.0-beta.1", AppUpdateManager.sanitizeReleaseTag("v2.2.0-beta.1"))
        assertEquals("2.2.0-alpha.9", AppUpdateManager.sanitizeReleaseTag("2.2.0-alpha.9"))
        assertEquals("2.2.0-rc1", AppUpdateManager.sanitizeReleaseTag("v2.2.0-rc1"))
    }

    @Test
    fun sanitizeReleaseTagRejectsPathTraversalAndArbitrarySuffixes() {
        val maliciousTags =
            listOf(
                "",
                "vv2.1.2",
                "vV2.1.2",
                "VV2.1.2",
                "v9.9.9/../../evil",
                "9.9.9/../../evil",
                "../2.1.2",
                "2.1.2..",
                "2.1.2\\evil",
                "2.1.2-beta.1/nested",
                "2.1.2-beta.1..evil",
                "v2.1.2\u0000evil",
                "2.1.2;rm -rf /",
            )
        for (tag in maliciousTags) {
            assertNull("Expected tag to be rejected: $tag", AppUpdateManager.sanitizeReleaseTag(tag))
        }
    }

    @After
    fun resetUpdaterState() {
        AppUpdateManager.setStateForTest(AppUpdateManager.State.Idle)
    }

    @Test
    fun apkFileForVersionConfinesFileToUpdatesDirAndRejectsTraversal() {
        val updatesDir = Files.createTempDirectory("sleeve-updates-test").toFile()
        try {
            val valid = AppUpdateManager.apkFileForVersion(updatesDir, "v2.1.2")
            assertNotNull(valid)
            assertEquals("Sleeve-2.1.2-release.apk", valid!!.name)
            assertEquals(updatesDir.canonicalFile, valid.parentFile?.canonicalFile)

            assertNull(AppUpdateManager.apkFileForVersion(updatesDir, "2.1.2/../../evil"))
            assertNull(AppUpdateManager.apkFileForVersion(updatesDir, "../evil"))
            assertNull(AppUpdateManager.apkFileForVersion(updatesDir, "2.1.2\\..\\evil"))
        } finally {
            updatesDir.deleteRecursively()
        }
    }

    private data class RecordedRequest(
        val path: String,
        val headers: Map<String, String>,
    )

    private data class MockResponse(
        val status: Int,
        val reason: String,
        val headers: Map<String, String> = emptyMap(),
        val body: String = "",
    )

    private class MiniHttpServer(
        handler: (RecordedRequest) -> MockResponse,
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int = socket.localPort
        @Volatile private var running = true

        init {
            thread(isDaemon = true) {
                while (running) {
                    val client =
                        try {
                            socket.accept()
                        } catch (_: Exception) {
                            break
                        }
                    try {
                        client.soTimeout = 5_000
                        val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                        val requestLine = reader.readLine() ?: continue
                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                        val reqHeaders = mutableMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val colon = line.indexOf(':')
                            if (colon > 0) {
                                reqHeaders[line.substring(0, colon).trim().lowercase()] =
                                    line.substring(colon + 1).trim()
                            }
                        }
                        val resp = handler(RecordedRequest(path, reqHeaders))
                        val bodyBytes = resp.body.toByteArray()
                        val raw = buildString {
                            append("HTTP/1.1 ${resp.status} ${resp.reason}\r\n")
                            for ((k, v) in resp.headers) {
                                append("$k: $v\r\n")
                            }
                            if (resp.status != 304) {
                                append("Content-Length: ${bodyBytes.size}\r\n")
                            }
                            append("Connection: close\r\n\r\n")
                        }
                        val out = client.getOutputStream()
                        out.write(raw.toByteArray())
                        if (resp.status != 304 && bodyBytes.isNotEmpty()) {
                            out.write(bodyBytes)
                        }
                        out.flush()
                    } catch (_: Exception) {
                    } finally {
                        runCatching { client.close() }
                    }
                }
            }
        }

        override fun close() {
            running = false
            runCatching { socket.close() }
        }
    }

    @Test
    fun fetchReleasesSendsHeadersCachesEtagAndServesCachedBodyOn304() {
        val cacheDir = Files.createTempDirectory("sleeve-etag-cache").toFile()
        val requestCount = AtomicInteger(0)
        var secondRequestIfNoneMatch: String? = null
        var firstRequestUserAgent: String? = null
        var firstRequestAccept: String? = null
        val payload =
            """[{"tag_name":"v2.4.0","prerelease":false,"draft":false,"assets":[{"name":"Sleeve-arm64-release.apk","browser_download_url":"https://example.invalid/arm64.apk"}]}]"""

        val server = MiniHttpServer { req ->
            val call = requestCount.incrementAndGet()
            if (call == 1) {
                firstRequestUserAgent = req.headers["user-agent"]
                firstRequestAccept = req.headers["accept"]
                MockResponse(
                    status = 200,
                    reason = "OK",
                    headers = mapOf("ETag" to """W/"rel-240""""),
                    body = payload,
                )
            } else {
                secondRequestIfNoneMatch = req.headers["if-none-match"]
                MockResponse(status = 304, reason = "Not Modified")
            }
        }
        try {
            val url = "http://127.0.0.1:${server.port}/releases"
            val cache = AppUpdateManager.ReleaseCache(cacheDir)

            val first = AppUpdateManager.fetchReleases(url, cache, versionName = "2.4.0-rc.1")
            assertEquals(1, first.size)
            assertEquals("v2.4.0", first.first()["tag_name"]?.jsonPrimitive?.content)
            assertTrue(firstRequestUserAgent.orEmpty().startsWith("Sleeve/2.4.0-rc.1"))
            assertEquals("application/vnd.github+json", firstRequestAccept)
            assertEquals("""W/"rel-240"""", cache.read()?.etag)

            val second = AppUpdateManager.fetchReleases(url, cache, versionName = "2.4.0-rc.1")
            assertEquals("""W/"rel-240"""", secondRequestIfNoneMatch)
            assertEquals(1, second.size)
            assertEquals("v2.4.0", second.first()["tag_name"]?.jsonPrimitive?.content)
        } finally {
            server.close()
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun fetchReleasesRecoversFromCorruptCacheOn304() {
        val cacheDir = Files.createTempDirectory("sleeve-corrupt-cache").toFile()
        val cache = AppUpdateManager.ReleaseCache(cacheDir)
        cache.write("W/\"stale\"", "{not valid json")
        val payload = """[{"tag_name":"v2.4.0","prerelease":false,"draft":false,"assets":[]}]"""
        val callCount = AtomicInteger(0)

        val server = MiniHttpServer { req ->
            val call = callCount.incrementAndGet()
            val ifNoneMatch = req.headers["if-none-match"]
            if (call == 1 && ifNoneMatch != null) {
                MockResponse(status = 304, reason = "Not Modified")
            } else {
                MockResponse(
                    status = 200,
                    reason = "OK",
                    headers = mapOf("ETag" to "\"fresh-etag\""),
                    body = payload,
                )
            }
        }
        try {
            val url = "http://127.0.0.1:${server.port}/releases"
            val releases = AppUpdateManager.fetchReleases(url, cache, versionName = "2.4.0-rc.1")
            assertEquals(2, callCount.get())
            assertEquals(1, releases.size)
            assertEquals("\"fresh-etag\"", cache.read()?.etag)
        } finally {
            server.close()
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun fetchReleasesTurns403And429RateLimitIntoHumanMessageAndSetsBackoff() {
        val cacheDir = Files.createTempDirectory("sleeve-ratelimit-cache").toFile()
        val nowMs = 1_700_000_000_000L
        val resetEpoch = (nowMs / 1000L) + 12 * 60L

        val server = MiniHttpServer { req ->
            when (req.path) {
                "/rate-403" ->
                    MockResponse(
                        status = 403,
                        reason = "Forbidden",
                        headers =
                            mapOf(
                                "X-RateLimit-Remaining" to "0",
                                "X-RateLimit-Reset" to resetEpoch.toString(),
                            ),
                        body = """{"message":"API rate limit exceeded for 203.0.113.10."}""",
                    )
                "/rate-429" ->
                    MockResponse(
                        status = 429,
                        reason = "Too Many Requests",
                        headers = mapOf("Retry-After" to "180"),
                    )
                else -> MockResponse(status = 403, reason = "Forbidden")
            }
        }
        try {
            val cache = AppUpdateManager.ReleaseCache(cacheDir)
            val err403 =
                assertThrows(IllegalStateException::class.java) {
                    AppUpdateManager.fetchReleases(
                        apiUrl = "http://127.0.0.1:${server.port}/rate-403",
                        cache = cache,
                        nowMs = nowMs,
                    )
                }
            assertFalse(err403.message.orEmpty().contains("GitHub API returned 403"))
            assertTrue(err403.message.orEmpty().contains("rate limit", ignoreCase = true))
            assertTrue(err403.message.orEmpty().contains("12 min"))
            assertEquals(nowMs + 12 * 60_000L, cache.readRateLimitUntil(nowMs))

            cache.clearRateLimit()
            val err429 =
                assertThrows(IllegalStateException::class.java) {
                    AppUpdateManager.fetchReleases(
                        apiUrl = "http://127.0.0.1:${server.port}/rate-429",
                        cache = cache,
                        nowMs = nowMs,
                    )
                }
            assertTrue(err429.message.orEmpty().contains("rate limit", ignoreCase = true))
            assertTrue(err429.message.orEmpty().contains("3 min"))

            cache.clearRateLimit()
            val errPlain403 =
                assertThrows(IllegalStateException::class.java) {
                    AppUpdateManager.fetchReleases(
                        apiUrl = "http://127.0.0.1:${server.port}/plain-403",
                        cache = cache,
                        nowMs = nowMs,
                    )
                }
            assertFalse(errPlain403.message.orEmpty().contains("GitHub API returned 403"))
            assertTrue(errPlain403.message.orEmpty().contains("HTTP 403"))
        } finally {
            server.close()
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun bannerHidesFailuresOnHomeScreenAndDismissFailureClearsOnlyFailedState() {
        val failed = AppUpdateManager.State.Failed("GitHub rate limit reached. Try again shortly.")
        assertFalse(AppUpdateManager.shouldShowBanner(failed, showFailure = false))
        assertTrue(AppUpdateManager.shouldShowBanner(failed, showFailure = true))

        AppUpdateManager.setStateForTest(failed)
        AppUpdateManager.dismissFailure()
        assertEquals(AppUpdateManager.State.Idle, AppUpdateManager.state.value)
        assertFalse(AppUpdateManager.shouldShowBanner(AppUpdateManager.state.value, showFailure = true))

        val available =
            AppUpdateManager.State.Available("2.4.0", "https://example.invalid/Sleeve.apk")
        AppUpdateManager.setStateForTest(available)
        assertTrue(AppUpdateManager.shouldShowBanner(available, showFailure = false))
        AppUpdateManager.dismissFailure()
        assertEquals(available, AppUpdateManager.state.value)
    }
}
