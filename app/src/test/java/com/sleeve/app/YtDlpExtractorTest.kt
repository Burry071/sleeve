package com.sleeve.app

import com.sleeve.app.download.engine.YtDlpExtractor
import com.sleeve.app.download.engine.formatSorter
import com.sleeve.app.download.model.DownloadPreferences
import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.FORMAT_COMPATIBILITY
import com.sleeve.app.util.FORMAT_QUALITY
import com.sleeve.app.util.HIGH
import com.sleeve.app.util.M4A
import com.sleeve.app.util.OPUS
import com.sleeve.app.util.RedditResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class YtDlpExtractorTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `buildYoutubeExtractorArgs merges client and subtitle skip into one youtube arg`() {
        assertEquals(
            "",
            YtDlpExtractor.buildYoutubeExtractorArgs(
                clients = null,
                autoSubtitle = false,
                autoTranslatedSubtitles = false,
            ),
        )
        assertEquals(
            "",
            YtDlpExtractor.buildYoutubeExtractorArgs(
                clients = "   ",
                autoSubtitle = true,
                autoTranslatedSubtitles = true,
            ),
        )
        assertEquals(
            "youtube:skip=translated_subs",
            YtDlpExtractor.buildYoutubeExtractorArgs(
                clients = null,
                autoSubtitle = true,
                autoTranslatedSubtitles = false,
            ),
        )
        assertEquals(
            "youtube:player_client=tv,web_embedded",
            YtDlpExtractor.buildYoutubeExtractorArgs(
                clients = "tv,web_embedded",
                autoSubtitle = false,
                autoTranslatedSubtitles = false,
            ),
        )
        assertEquals(
            "youtube:player_client=tv,web_embedded;skip=translated_subs",
            YtDlpExtractor.buildYoutubeExtractorArgs(
                clients = "tv,web_embedded",
                autoSubtitle = true,
                autoTranslatedSubtitles = false,
            ),
        )
        assertEquals(
            "youtube:player_client=visionos",
            YtDlpExtractor.buildYoutubeExtractorArgs(
                clients = "visionos",
                autoSubtitle = true,
                autoTranslatedSubtitles = true,
            ),
        )
    }

    @Test
    fun `buildVideoInfoRequest delegates proxy sorter cookies and merged youtube extractor args`() {
        var cookieUserAgent: String? = null
        val prefs =
            DownloadPreferencesFactory.EMPTY.copy(
                extractAudio = true,
                autoSubtitle = true,
                autoTranslatedSubtitles = false,
                cookies = true,
                userAgentString = "CustomUA/1.0",
                proxy = true,
                proxyUrl = "http://127.0.0.1:8080",
                forceIpv4 = true,
                restrictFilenames = true,
                videoFormat = FORMAT_COMPATIBILITY,
                videoResolution = 3,
                useCustomAudioPreset = true,
                audioFormat = OPUS,
                audioQuality = HIGH,
            )

        val command =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                    clients = "tv,web_embedded",
                    playlistIndex = null,
                    preferences = prefs,
                    customUserAgentEnabled = true,
                    applyCookies = { ua ->
                        cookieUserAgent = ua
                        addOption("--cookies", "/tmp/test-cookies.txt")
                    },
                )
                .buildCommand()

        assertEquals("CustomUA/1.0", cookieUserAgent)
        assertTrue(command.containsPair("-o", YtDlpExtractor.EXTRACTOR_OUTPUT_TEMPLATE))
        assertTrue(
            command.containsPair(
                "--extractor-args",
                "youtube:player_client=tv,web_embedded;skip=translated_subs",
            )
        )
        assertEquals(1, command.count { it == "--extractor-args" })
        assertTrue(command.contains("-x"))
        assertTrue(command.contains("--restrict-filenames"))
        assertTrue(command.contains("-4"))
        assertTrue(command.contains("--write-auto-subs"))
        assertTrue(command.contains("--dump-single-json"))
        assertTrue(command.contains("--no-playlist"))
        assertTrue(command.containsPair("-R", "1"))
        assertTrue(command.containsPair("--socket-timeout", "5"))
        assertTrue(command.containsPair("--proxy", "http://127.0.0.1:8080"))
        assertTrue(command.containsPair("-S", formatSorter(prefs)))
        assertTrue(command.containsPair("--cookies", "/tmp/test-cookies.txt"))
    }

    @Test
    fun `buildVideoInfoRequest uses playlist-items and dump-json when playlistIndex is provided`() {
        var cookiesCalled = false
        val command =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = "https://www.reddit.com/r/videos/comments/abc123/test/",
                    clients = null,
                    playlistIndex = 4,
                    preferences =
                        DownloadPreferencesFactory.EMPTY.copy(
                            cookies = false,
                            formatSorting = true,
                            sortingFields = "res:720,+size",
                        ),
                    customUserAgentEnabled = false,
                    applyCookies = {
                        cookiesCalled = true
                        this
                    },
                )
                .buildCommand()

        assertFalse("cookies hook must not run when cookies=false", cookiesCalled)
        assertTrue(command.containsPair("--playlist-items", "4"))
        assertTrue(command.contains("--dump-json"))
        assertFalse(command.contains("--dump-single-json"))
        assertTrue(command.containsPair("-S", "res:720,+size"))
        assertTrue(command.containsPair("--user-agent", RedditResolver.BROWSER_UA))
        assertFalse(command.contains("--extractor-args"))
    }

    @Test
    fun `guarded urls send yt-dlp through the guard proxy and the user proxy still wins`() {
        fun proxyOf(url: String, prefs: DownloadPreferences): String? {
            val command =
                YtDlpExtractor.buildVideoInfoRequest(
                        url = url,
                        clients = null,
                        playlistIndex = null,
                        preferences = prefs,
                        customUserAgentEnabled = false,
                    )
                    .buildCommand()
            return command.getOrNull(command.indexOf("--proxy") + 1)?.takeIf { "--proxy" in command }
        }
        val empty = DownloadPreferencesFactory.EMPTY
        val guarded = proxyOf("https://files.example.org/v.mp4", empty)
        assertTrue("$guarded", guarded!!.startsWith("http://any:") && "@127.0.0.1:" in guarded)
        val v4 = proxyOf("https://files.example.org/v.mp4", empty.copy(forceIpv4 = true))
        assertTrue("$v4", v4!!.startsWith("http://v4:"))
        // Known extractor hosts route through the guard too now; the
        // rollback flag restores the old unguarded YouTube routing.
        val youtube = proxyOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ", empty)
        assertTrue("$youtube", youtube!!.startsWith("http://any:") && "@127.0.0.1:" in youtube)
        assertEquals(
            null,
            proxyOf(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                empty.copy(guardKnownExtractorHosts = false),
            ),
        )
        // Unparseable signed URLs fail closed into the guard, flag or not.
        val malformed = proxyOf("https://cdn.example.com/video?sig=a|b", empty)
        assertTrue("$malformed", malformed!!.startsWith("http://any:"))
        val malformedFlagOff =
            proxyOf(
                "https://cdn.example.com/video?sig=a|b",
                empty.copy(guardKnownExtractorHosts = false),
            )
        assertTrue("$malformedFlagOff", malformedFlagOff!!.startsWith("http://any:"))
        // User proxy still wins on known hosts, exactly one --proxy.
        assertEquals(
            "socks5://127.0.0.1:1080",
            proxyOf(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                empty.copy(proxy = true, proxyUrl = "socks5://127.0.0.1:1080"),
            ),
        )
        assertEquals(
            "socks5://127.0.0.1:1080",
            proxyOf(
                "https://files.example.org/v.mp4",
                empty.copy(proxy = true, proxyUrl = "socks5://127.0.0.1:1080"),
            ),
        )
        val playlist =
            YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                    playlistURL = "https://files.example.org/list",
                    preferences = empty,
                    customUserAgentEnabled = false,
                )
                .buildCommand()
        assertTrue(playlist[playlist.indexOf("--proxy") + 1].startsWith("http://any:"))
    }

    @Test
    fun `buildPlaylistOrVideoInfoRequest delegates flat-playlist options and sorter`() {
        var cookieUserAgent: String? = null
        val prefs =
            DownloadPreferencesFactory.EMPTY.copy(
                extractAudio = true,
                proxy = true,
                proxyUrl = "socks5://127.0.0.1:1080",
                forceIpv4 = true,
                cookies = true,
                userAgentString = "PlaylistUA/2.0",
                restrictFilenames = true,
                videoFormat = FORMAT_QUALITY,
                supportAv1HardwareDecoding = true,
                videoResolution = 1,
            )

        val command =
            YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                    playlistURL = "https://www.reddit.com/r/videos/comments/xyz/item/",
                    preferences = prefs,
                    customUserAgentEnabled = false,
                    applyCookies = { ua ->
                        cookieUserAgent = ua
                        addOption("--cookies", "/tmp/playlist-cookies.txt")
                    },
                )
                .buildCommand()

        assertEquals("PlaylistUA/2.0", cookieUserAgent)
        assertTrue(command.contains("--flat-playlist"))
        assertTrue(command.contains("--dump-single-json"))
        assertTrue(command.containsPair("-o", YtDlpExtractor.EXTRACTOR_OUTPUT_TEMPLATE))
        assertTrue(command.containsPair("--proxy", "socks5://127.0.0.1:1080"))
        assertTrue(command.containsPair("-S", "res:2160,vcodec:av01"))
        assertTrue(command.containsPair("--user-agent", RedditResolver.BROWSER_UA))
        assertTrue(command.contains("-x"))
        assertTrue(command.contains("-4"))
        assertTrue(command.contains("--restrict-filenames"))
    }

    @Test
    fun `buildCustomCommandBaseRequest applies base flags without emitting config-locations`() {
        var archiveApplied = false
        val command =
            YtDlpExtractor.buildCustomCommandBaseRequest(
                    urlList = listOf("https://example.com/v1"),
                    preferences =
                        DownloadPreferencesFactory.EMPTY.copy(
                            commandDirectory = "/tmp/cmd",
                            aria2c = true,
                            useDownloadArchive = true,
                            restrictFilenames = true,
                        ),
                    applyArchive = {
                        archiveApplied = true
                        addOption("--download-archive", "/tmp/archive.txt")
                    },
                )
                .buildCommand()

        // Custom commands route through the guard before the template.
        val proxyIndex = command.indexOf("--proxy")
        assertTrue("custom command must carry guard proxy", proxyIndex >= 0)
        assertTrue(command[proxyIndex + 1].startsWith("http://any:"))
        assertTrue(archiveApplied)
        assertTrue(command.containsPair("-P", "/tmp/cmd"))
        assertTrue(command.contains("--newline"))
        assertTrue(command.containsPair("--downloader", "libaria2c.so"))
        assertTrue(command.containsPair("--download-archive", "/tmp/archive.txt"))
        assertTrue(command.contains("--restrict-filenames"))
        assertFalse(command.contains("--config-locations"))
    }

    @Test
    fun `guard proxy block stops the ladder and origin 403 does not`() {
        assertTrue(
            YtDlpExtractor.isGuardProxyBlock(
                "ERROR: Unable to download webpage: Tunnel connection failed: 403 Forbidden",
            ),
        )
        assertTrue(
            YtDlpExtractor.isGuardProxyBlock(
                "ERROR: ProxyError: Unable to connect to proxy",
            ),
        )
        assertFalse(
            YtDlpExtractor.isGuardProxyBlock(
                "ERROR: [youtube] abc: HTTP Error 403: Forbidden",
            ),
        )
        assertFalse(YtDlpExtractor.isGuardProxyBlock("ERROR: Sign in to confirm your age"))
        assertFalse(YtDlpExtractor.isGuardProxyBlock(null))
        assertFalse(YtDlpExtractor.isGuardProxyBlock(""))
    }

    @Test
    fun `DownloadUtil toFormatSorter delegates to canonical YtDlpRequestOptions formatSorter`() {
        val prefs =
            DownloadPreferencesFactory.EMPTY.copy(
                videoFormat = FORMAT_QUALITY,
                supportAv1HardwareDecoding = false,
                videoResolution = 2,
                useCustomAudioPreset = true,
                audioFormat = M4A,
                audioQuality = HIGH,
            )

        val expected = formatSorter(prefs)
        val actual = with(DownloadUtil) { prefs.toFormatSorter() }

        assertEquals("res:1440,vcodec:vp9.2,acodec:aac,abr~192", expected)
        assertEquals(expected, actual)
    }

    @Test
    fun `DownloadPreferences model alias and factory match DownloadUtil nested type`() {
        val viaAlias: DownloadPreferences = DownloadPreferencesFactory.EMPTY
        val viaDownloadUtil: DownloadUtil.DownloadPreferences = DownloadUtil.DownloadPreferences.EMPTY

        assertEquals(DownloadUtil.DownloadPreferences::class.java, DownloadPreferences::class.java)
        assertSame(viaAlias, viaDownloadUtil)

        assertTrue(DownloadPreferencesFactory.shouldMergeToMkv(true, true, false))
        assertTrue(DownloadPreferencesFactory.shouldMergeToMkv(false, false, true))
        assertFalse(DownloadPreferencesFactory.shouldMergeToMkv(true, false, false))
        assertFalse(DownloadPreferencesFactory.shouldMergeToMkv(false, true, false))

        var supplierInvoked = false
        assertEquals(
            "",
            DownloadPreferencesFactory.resolveUserAgentString(false) {
                supplierInvoked = true
                "ShouldNotBeRead"
            },
        )
        assertFalse(supplierInvoked)
        assertEquals(
            "Agent/3.0",
            DownloadPreferencesFactory.resolveUserAgentString(true) {
                supplierInvoked = true
                "Agent/3.0"
            },
        )
        assertTrue(supplierInvoked)
    }

    @Test
    fun `DownloadUtil custom command helpers delegate identically to YtDlpExtractor`() {
        val raw = "--exec id https://example.com/a http://example.org/b file:///etc/passwd"
        assertEquals(
            YtDlpExtractor.sanitizeCustomCommandUrls(raw),
            DownloadUtil.sanitizeCustomCommandUrls(raw),
        )

        val cacheDir = tmp.newFolder("cmd-cache")
        assertEquals(
            YtDlpExtractor.customCommandConfigFile(cacheDir, "task-42"),
            DownloadUtil.customCommandConfigFile(cacheDir, "task-42"),
        )
    }

    @Test
    fun `buildVideoInfoRequest passes a captured stream's Referer, UA and same-origin cookie`() {
        val captured =
            DownloadPreferencesFactory.EMPTY.copy(
                cookies = false,
                referer = "https://movies.example/watch/9",
                userAgentString = "PageUA/1",
            )
        val command =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = "https://cdn.example.com/hls/stream",
                    clients = null,
                    playlistIndex = null,
                    preferences = captured,
                    customUserAgentEnabled = false,
                    sessionCookie = "sid=1",
                )
                .buildCommand()
        assertTrue(command.containsPair("--add-headers", "Referer:https://movies.example/watch/9"))
        assertTrue(command.containsPair("--add-headers", "Cookie:sid=1"))
        assertTrue(command.containsPair("--user-agent", "PageUA/1"))
        assertEquals(1, command.count { it == "--user-agent" })

        val withCookieFile =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = "https://cdn.example.com/hls/stream",
                    clients = null,
                    playlistIndex = null,
                    preferences = captured.copy(cookies = true),
                    customUserAgentEnabled = false,
                    applyCookies = { addOption("--cookies", "/tmp/c.txt") },
                )
                .buildCommand()
        assertTrue(withCookieFile.containsPair("--add-headers", "Referer:https://movies.example/watch/9"))
        assertFalse(withCookieFile.contains("--user-agent"))

        val plain =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                    clients = null,
                    playlistIndex = null,
                    preferences = DownloadPreferencesFactory.EMPTY.copy(cookies = false, userAgentString = "UA"),
                    customUserAgentEnabled = false,
                )
                .buildCommand()
        assertFalse(plain.contains("--add-headers"))
        assertFalse(plain.contains("--user-agent"))
    }

    @Test
    fun `every extractor output template ends in an explicit extension`() {
        val prefs = DownloadPreferencesFactory.EMPTY
        val commands =
            listOf(
                YtDlpExtractor.buildVideoInfoRequest(
                        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                        clients = null,
                        playlistIndex = null,
                        preferences = prefs,
                        customUserAgentEnabled = false,
                        applyCookies = { this },
                    )
                    .buildCommand(),
                YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                        playlistURL = "https://www.youtube.com/playlist?list=PL1",
                        preferences = prefs,
                        customUserAgentEnabled = false,
                        applyCookies = { this },
                    )
                    .buildCommand(),
            )
        commands.forEach { command ->
            val templates = command.windowed(2).filter { it[0] == "-o" }.map { it[1] }
            assertTrue("no -o in $command", templates.isNotEmpty())
            templates.forEach { assertTrue(it, it.endsWith(".%(ext)s")) }
        }
        // The shared base name stays extension-free for callers that append their own.
        assertEquals("%(title).200B", DownloadUtil.BASENAME)
    }

    private fun List<String>.containsPair(option: String, value: String): Boolean =
        withIndex().any { (index, item) -> item == option && getOrNull(index + 1) == value }
}
